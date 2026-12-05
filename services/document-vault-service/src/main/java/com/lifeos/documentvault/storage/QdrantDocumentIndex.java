package com.lifeos.documentvault.storage;

import com.lifeos.contracts.documentembedding.DocumentEmbedding;
import com.lifeos.documentvault.config.QdrantDocumentProperties;
import com.lifeos.documentvault.domain.VaultDocument;
import com.lifeos.documentvault.service.DocumentVaultMetrics;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Optional, best-effort vector projection; the Postgres document row remains authoritative. */
@Component
public class QdrantDocumentIndex {

    private final RestClient restClient;
    private final QdrantDocumentProperties properties;
    private final DocumentVaultMetrics metrics;
    private final AtomicBoolean collectionReady = new AtomicBoolean();
    private final Semaphore searchPermits = new Semaphore(32);

    @Autowired
    public QdrantDocumentIndex(
            RestClient.Builder builder, QdrantDocumentProperties properties, DocumentVaultMetrics metrics) {
        HttpClient httpClient = HttpClient.newBuilder().connectTimeout(properties.getTimeout()).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(properties.getTimeout());
        restClient = builder.baseUrl(properties.getBaseUrl()).requestFactory(factory).build();
        this.properties = properties;
        this.metrics = metrics;
    }

    QdrantDocumentIndex(RestClient restClient, QdrantDocumentProperties properties, DocumentVaultMetrics metrics) {
        this.restClient = restClient;
        this.properties = properties;
        this.metrics = metrics;
    }

    public void index(VaultDocument document, String searchableText) {
        if (!properties.isEnabled() || document == null || !StringUtils.hasText(searchableText)) {
            return;
        }
        try {
            ensureCollection();
            List<Map<String, Object>> points = points(document, searchableText);
            if (!points.isEmpty()) {
                restClient.put()
                        .uri(uriBuilder -> uriBuilder.path("/collections/{collection}/points")
                                .queryParam("wait", "true")
                                .build(properties.getCollection()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .headers(this::addApiKey)
                        .body(Map.of("points", points))
                        .retrieve()
                        .toBodilessEntity();
            }
            metrics.record("vector_index", "success");
        } catch (RuntimeException exception) {
            collectionReady.set(false);
            // Vector indexing is eventually consistent and must not make an already committed
            // document unavailable. Retrieval reports dependency degradation separately.
            metrics.record("vector_index", "unavailable");
        }
    }

    private void ensureCollection() {
        if (collectionReady.get()) {
            return;
        }
        synchronized (collectionReady) {
            if (collectionReady.get()) {
                return;
            }
            try {
                restClient.put()
                        .uri("/collections/{collection}", properties.getCollection())
                        .contentType(MediaType.APPLICATION_JSON)
                        .headers(this::addApiKey)
                        .body(Map.of(
                                "vectors", Map.of("size", properties.getVectorSize(), "distance", "Cosine")))
                        .retrieve()
                        .toBodilessEntity();
            } catch (RestClientResponseException exception) {
                if (exception.getStatusCode().value() != 409) {
                    throw exception;
                }
            }
            collectionReady.set(true);
        }
    }

    private List<Map<String, Object>> points(VaultDocument document, String searchableText) {
        int chunkSize = properties.getMaxChunkCharacters();
        int maxChunks = properties.getMaxChunksPerDocument();
        List<Map<String, Object>> points = new ArrayList<>();
        for (int offset = 0, chunkNumber = 0;
                offset < searchableText.length() && chunkNumber < maxChunks;
                offset += chunkSize, chunkNumber++) {
            String snippet = searchableText.substring(offset, Math.min(searchableText.length(), offset + chunkSize)).strip();
            if (snippet.isBlank()) {
                continue;
            }
            UUID chunkId = UUID.nameUUIDFromBytes(
                    (document.getId() + ":" + document.getVersion() + ":" + chunkNumber)
                            .getBytes(StandardCharsets.UTF_8));
            points.add(Map.of(
                    "id", chunkId,
                    "vector", embed(snippet),
                    "payload", Map.of(
                            "document_id", document.getId(),
                            "chunk_id", chunkId,
                            "owner_account_id", document.getOwnerAccountId(),
                            "tenant_id", document.getTenantId(),
                            "document_version", document.getVersion(),
                            "snippet", snippet)));
        }
        return List.copyOf(points);
    }

    private float[] embed(String text) {
        return DocumentEmbedding.embed(text, properties.getVectorSize());
    }

    private void addApiKey(HttpHeaders headers) {
        if (StringUtils.hasText(properties.getApiKey())) {
            headers.set("api-key", properties.getApiKey());
        }
    }

    public enum Status {
        AVAILABLE, DISABLED, UNAVAILABLE
    }

    public record Candidate(java.util.UUID documentId, long version, double score) {
    }

    public record SearchResult(Status status, List<Candidate> candidates, boolean truncated) {
    }

    /** Admits searches without waiting for a permit and rejects malformed or cross-scope results. */
    public SearchResult search(java.util.UUID owner, String tenant, String query) {
        long started = System.nanoTime();
        Status status = Status.UNAVAILABLE;
        boolean acquired = false;
        try {
            if (!properties.isEnabled()) {
                status = Status.DISABLED;
                return new SearchResult(status, List.of(), false);
            }
            acquired = searchPermits.tryAcquire();
            if (!acquired) {
                return new SearchResult(status, List.of(), false);
            }
            int limit = properties.getMaxSearchCandidates();
            JsonNode response = restClient.post()
                    .uri("/collections/{collection}/points/search", properties.getCollection())
                    .contentType(MediaType.APPLICATION_JSON)
                    .headers(this::addApiKey)
                    .body(Map.of(
                            "vector", embed(query),
                            "limit", limit,
                            "with_payload", List.of("document_id", "document_version", "owner_account_id", "tenant_id"),
                            "with_vector", false,
                            "filter", Map.of("must", List.of(
                                    Map.of("key", "owner_account_id", "match", Map.of("value", owner.toString())),
                                    Map.of("key", "tenant_id", "match", Map.of("value", tenant))))))
                    .exchange((request, upstream) -> {
                        // Close the transport stream before Spring closes the response and tries to drain it.
                        try (var body = upstream.getBody()) {
                            if (!upstream.getStatusCode().is2xxSuccessful()) {
                                throw new IllegalArgumentException("vector request failed");
                            }
                            // Only point coordinates, scope and scores are expected in this response.
                            int maxResponseBytes = 1024 * (limit + 1);
                            byte[] bytes = body.readNBytes(maxResponseBytes + 1);
                            if (bytes.length > maxResponseBytes) {
                                throw new IllegalArgumentException("vector response exceeded its byte limit");
                            }
                            return JsonMapper.shared().readTree(bytes);
                        }
                    });
            JsonNode points = response.path("result");
            if (!points.isArray() || points.size() > limit) {
                throw new IllegalArgumentException("invalid vector response");
            }
            List<Candidate> candidates = new ArrayList<>(points.size());
            for (JsonNode point : points) {
                JsonNode payload = point.path("payload");
                JsonNode score = point.path("score");
                JsonNode version = payload.path("document_version");
                if (!score.isNumber() || !Double.isFinite(score.asDouble()) || !version.isIntegralNumber()
                        || !version.canConvertToLong() || version.asLong() < 0
                        || !owner.toString().equals(payload.path("owner_account_id").asText(null))
                        || !tenant.equals(payload.path("tenant_id").asText(null))) {
                    throw new IllegalArgumentException("invalid vector point");
                }
                String id = payload.path("document_id").asText(null);
                var documentId = java.util.UUID.fromString(id);
                if (!documentId.toString().equals(id)) {
                    throw new IllegalArgumentException("invalid document ID");
                }
                candidates.add(new Candidate(documentId, version.asLong(), score.asDouble()));
            }
            status = Status.AVAILABLE;
            return new SearchResult(status, List.copyOf(candidates), candidates.size() == limit);
        } catch (RuntimeException exception) {
            return new SearchResult(Status.UNAVAILABLE, List.of(), false);
        } finally {
            if (acquired) {
                searchPermits.release();
            }
            metrics.recordVectorSearch(status.name().toLowerCase(java.util.Locale.ROOT), System.nanoTime() - started);
        }
    }
}
