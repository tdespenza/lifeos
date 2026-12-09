package com.lifeos.documentvault.storage;

import com.lifeos.documentvault.config.QdrantDocumentProperties;
import com.lifeos.documentvault.domain.VaultDocument;
import com.lifeos.documentvault.service.DocumentVaultMetrics;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

/** Optional, best-effort vector projection; the Postgres document row remains authoritative. */
@Component
public class QdrantDocumentIndex {

    private final RestClient restClient;
    private final DocumentChunks chunks;
    private final QdrantDocumentProperties properties;
    private final DocumentVaultMetrics metrics;
    private final AtomicBoolean collectionReady = new AtomicBoolean();

    @Autowired
    public QdrantDocumentIndex(
            RestClient.Builder builder, QdrantDocumentProperties properties, DocumentVaultMetrics metrics,
            DocumentChunks chunks) {
        HttpClient httpClient = HttpClient.newBuilder().connectTimeout(properties.getTimeout()).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(properties.getTimeout());
        restClient = builder.baseUrl(properties.getBaseUrl()).requestFactory(factory).build();
        this.properties = properties;
        this.chunks = chunks;
        this.metrics = metrics;
    }

    QdrantDocumentIndex(RestClient restClient, QdrantDocumentProperties properties, DocumentVaultMetrics metrics) {
        this.restClient = restClient;
        this.properties = properties;
        this.chunks = new DocumentChunks(properties);
        this.metrics = metrics;
    }

    public boolean isEnabled() {
        return properties.isEnabled();
    }

    public void index(VaultDocument document, Supplier<String> sourceText, LongSupplier currentVersion) {
        if (!isEnabled()) {
            return;
        }
        try {
            List<Map<String, Object>> points = points(document, sourceText.get());
            if (!points.isEmpty()) {
                ensureCollection();
                restClient.put()
                        .uri(uriBuilder -> uriBuilder.path("/collections/{collection}/points")
                                .queryParam("wait", "true")
                                .queryParam("ordering", "strong")
                                .build(properties.getCollection()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .headers(this::addApiKey)
                        .body(Map.of("points", points))
                        .retrieve()
                        .toBodilessEntity();
            }
            // Read after the upsert so a late writer also removes its own superseded points.
            long version = currentVersion.getAsLong();
            if (version > 0) {
                deleteSupersededPoints(document, version);
            }
            metrics.record("vector_index", "success");
        } catch (RuntimeException exception) {
            collectionReady.set(false);
            // Vector indexing is eventually consistent and must not make an already committed
            // document unavailable. Retrieval reports dependency degradation separately.
            metrics.record("vector_index", "unavailable");
        }
    }

    private void deleteSupersededPoints(VaultDocument document, long currentVersion) {
        ensureCollection();
        restClient.post()
                .uri(uriBuilder -> uriBuilder.path("/collections/{collection}/points/delete")
                        .queryParam("wait", "true")
                        .queryParam("ordering", "strong")
                        .build(properties.getCollection()))
                .contentType(MediaType.APPLICATION_JSON)
                .headers(this::addApiKey)
                .body(Map.of("filter", Map.of("must", List.of(
                        Map.of("key", "document_id", "match", Map.of("value", document.getId())),
                        Map.of("key", "owner_account_id", "match", Map.of("value", document.getOwnerAccountId())),
                        Map.of("key", "tenant_id", "match", Map.of("value", document.getTenantId())),
                        Map.of("key", "document_version", "range", Map.of("lt", currentVersion))))))
                .retrieve()
                .toBodilessEntity();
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
        List<Map<String, Object>> points = new ArrayList<>();
        for (var chunk : chunks.partition(document, searchableText)) {
            points.add(Map.of(
                    "id", chunk.id(),
                    "vector", embed(chunk.text()),
                    "payload", Map.of(
                            "document_id", document.getId(),
                            "chunk_id", chunk.id(),
                            "owner_account_id", document.getOwnerAccountId(),
                            "tenant_id", document.getTenantId(),
                            "document_version", document.getVersion(),
                            "snippet", chunk.text())));
        }
        return List.copyOf(points);
    }

    private float[] embed(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            float[] vector = new float[properties.getVectorSize()];
            for (int index = 0; index < vector.length; index++) {
                int first = bytes[index % bytes.length] & 0xff;
                int second = bytes[(index * 7 + 3) % bytes.length] & 0xff;
                vector[index] = ((first / 255.0f) * 2.0f) - 1.0f + ((second / 255.0f) - 0.5f) * 0.05f;
            }
            return vector;
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is required", exception);
        }
    }

    private void addApiKey(HttpHeaders headers) {
        if (StringUtils.hasText(properties.getApiKey())) {
            headers.set("api-key", properties.getApiKey());
        }
    }
}
