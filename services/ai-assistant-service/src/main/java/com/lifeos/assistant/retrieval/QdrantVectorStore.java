package com.lifeos.assistant.retrieval;

import com.lifeos.grpc.document.v1.DocumentCandidate;
import com.lifeos.grpc.document.v1.DocumentEvidenceContract;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;

/** Bounded Qdrant REST adapter with owner filtering and no unbounded fallback scan. */
@Component
public class QdrantVectorStore {

    private static final int MAX_SEARCH_RESPONSE_BYTES = 16_384;

    private final RestClient restClient;
    private final JsonMapper mapper;
    private final ObservationRegistry observations;
    private final QdrantProperties properties;
    private final Semaphore permits = new Semaphore(32, true);

    @Autowired
    public QdrantVectorStore(
            RestClient.Builder builder, QdrantProperties properties, JsonMapper mapper, ObservationRegistry observations) {
        HttpClient client = HttpClient.newBuilder().connectTimeout(properties.getTimeout()).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(properties.getTimeout());
        restClient = builder.baseUrl(properties.getBaseUrl()).requestFactory(factory).build();
        this.properties = properties;
        this.mapper = mapper;
        this.observations = observations;
    }

    QdrantVectorStore(RestClient restClient, QdrantProperties properties) {
        this.restClient = restClient;
        this.properties = properties;
        mapper = JsonMapper.builder().build();
        observations = ObservationRegistry.NOOP;
    }

    public List<DocumentCandidate> search(UUID ownerAccountId, String query, int requestedLimit) {
        var observation = Observation.start("lifeos.assistant.grounding.vector", observations);
        String outcome = "unavailable";
        boolean acquired = properties.isEnabled() && permits.tryAcquire();
        try (var scope = observation.openScope()) {
            if (!acquired) {
                throw new GroundedAnswerUnavailableException();
            }
            int limit = Math.clamp(requestedLimit, 1,
                    Math.min(properties.getMaxResults(), DocumentEvidenceContract.MAX_CANDIDATES));
            String tenant = DocumentEvidenceContract.personalTenantId(ownerAccountId);
            var candidates = restClient.post()
                    .uri("/collections/{collection}/points/search", properties.getCollection())
                    .contentType(MediaType.APPLICATION_JSON)
                    .headers(this::addApiKey)
                    .body(Map.of(
                            "vector", DocumentEmbedding.embed(query, properties.getVectorSize()),
                            "limit", limit,
                            "with_payload", List.of("document_id", "chunk_id", "document_version"),
                            "with_vector", false,
                            "filter", Map.of("must", List.of(
                                    Map.of("key", "owner_account_id", "match", Map.of("value", ownerAccountId.toString())),
                                    Map.of("key", "tenant_id", "match", Map.of("value", tenant))))))
                    .exchange((request, response) -> {
                        if (!response.getStatusCode().is2xxSuccessful()) {
                            throw new GroundedAnswerUnavailableException();
                        }
                        byte[] bytes = response.getBody().readNBytes(MAX_SEARCH_RESPONSE_BYTES + 1);
                        if (bytes.length > MAX_SEARCH_RESPONSE_BYTES) {
                            throw new GroundedAnswerUnavailableException();
                        }
                        return parseCandidates(mapper.readTree(bytes), limit);
                    });
            outcome = "success";
            return candidates;
        } catch (RuntimeException ignored) {
            throw new GroundedAnswerUnavailableException();
        } finally {
            if (acquired) {
                permits.release();
            }
            observation.lowCardinalityKeyValue("outcome", outcome).stop();
        }
    }

    private static List<DocumentCandidate> parseCandidates(JsonNode response, int limit) {
        JsonNode points = response.path("result");
        if (!points.isArray() || points.size() > limit) {
            throw new GroundedAnswerUnavailableException();
        }
        var candidates = new LinkedHashSet<DocumentCandidate>();
        for (JsonNode point : points) {
            JsonNode payload = point.path("payload");
            JsonNode version = payload.path("document_version");
            if (!version.isIntegralNumber() || !version.canConvertToLong() || version.asLong() < 0) {
                throw new GroundedAnswerUnavailableException();
            }
            String documentId = payload.path("document_id").asText(null);
            String chunkId = payload.path("chunk_id").asText(null);
            DocumentEvidenceContract.canonicalId(documentId);
            DocumentEvidenceContract.canonicalId(chunkId);
            candidates.add(DocumentCandidate.newBuilder().setDocumentId(documentId)
                    .setChunkId(chunkId).setIndexedVersion(version.asLong()).build());
        }
        return List.copyOf(candidates);
    }

    public SearchResult fetchDocument(UUID ownerAccountId, UUID documentId) {
        if (!properties.isEnabled() || ownerAccountId == null || documentId == null) {
            return SearchResult.unavailable();
        }
        if (!permits.tryAcquire()) {
            return SearchResult.unavailable();
        }
        try {
            JsonNode response = restClient.post()
                    .uri("/collections/{collection}/points/scroll", properties.getCollection())
                    .contentType(MediaType.APPLICATION_JSON)
                    .headers(headers -> addApiKey(headers))
                    .body(Map.of(
                            "limit", properties.getMaxChunksPerDocument(),
                            "with_payload", true,
                            "filter", Map.of("must", List.of(
                                    Map.of("key", "owner_account_id", "match", Map.of("value", ownerAccountId.toString())),
                                    Map.of("key", "document_id", "match", Map.of("value", documentId.toString()))))))
                    .retrieve()
                    .body(JsonNode.class);
            return parse(response);
        } catch (RuntimeException exception) {
            return SearchResult.unavailable();
        } finally {
            permits.release();
        }
    }

    private SearchResult parse(JsonNode response) {
        if (response == null || !response.has("result")) {
            return SearchResult.unavailable();
        }
        JsonNode points = response.get("result");
        if (points.isObject()) {
            points = points.get("points");
        }
        if (points == null || !points.isArray()) {
            return SearchResult.unavailable();
        }
        List<RetrievedChunk> chunks = new ArrayList<>();
        for (JsonNode point : points) {
            JsonNode payload = point.path("payload");
            UUID documentId = uuid(payload.path("document_id").asText(null));
            UUID chunkId = uuid(payload.path("chunk_id").asText(null));
            String snippet = payload.path("snippet").asText("");
            if (documentId == null || chunkId == null || !StringUtils.hasText(snippet)
                    || snippet.length() > properties.getMaxChunkCharacters()) {
                continue;
            }
            chunks.add(new RetrievedChunk(
                    documentId,
                    chunkId,
                    snippet,
                    point.path("score").asDouble(0.0d),
                    payload.path("document_version").asLong(0L)));
        }
        return SearchResult.available(List.copyOf(chunks));
    }

    private void addApiKey(org.springframework.http.HttpHeaders headers) {
        if (StringUtils.hasText(properties.getApiKey())) {
            headers.set("api-key", properties.getApiKey());
        }
    }

    private static UUID uuid(String value) {
        try {
            return value == null ? null : UUID.fromString(value);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    public record RetrievedChunk(UUID documentId, UUID chunkId, String snippet, double score, long documentVersion) {

        public RetrievedChunk(UUID documentId, UUID chunkId, String snippet, double score) {
            this(documentId, chunkId, snippet, score, 0L);
        }
    }

    public record SearchResult(boolean available, List<RetrievedChunk> chunks) {

        static SearchResult unavailable() {
            return new SearchResult(false, List.of());
        }

        static SearchResult empty() {
            return new SearchResult(true, List.of());
        }

        static SearchResult available(List<RetrievedChunk> chunks) {
            return new SearchResult(true, chunks);
        }
    }
}
