package com.lifeos.assistant.retrieval;

import com.lifeos.assistant.authorization.AssistantSubject;
import com.lifeos.assistant.observability.RequestContext;
import jakarta.annotation.PreDestroy;
import java.net.http.HttpClient;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

/** Bounded, non-retrying Vault evidence client. */
@Component
public class AssistantVaultClient {
    private static final int MAX_RESPONSE_BYTES = 65536;
    private final RestClient client;
    private final AssistantVaultProperties properties;
    private final ObjectMapper mapper;
    private final Semaphore permits;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    @Autowired
    public AssistantVaultClient(RestClient.Builder builder, AssistantVaultProperties properties, ObjectMapper mapper) {
        this(buildClient(builder, properties), properties, mapper);
    }
    AssistantVaultClient(RestClient client, AssistantVaultProperties properties, ObjectMapper mapper) {
        this.client = client;
        this.properties = properties;
        this.mapper = mapper;
        this.permits = new Semaphore(properties.getMaxConcurrentRequests(), true);
    }
    private static RestClient buildClient(RestClient.Builder builder, AssistantVaultProperties properties) {
        HttpClient http = HttpClient.newBuilder().connectTimeout(properties.getConnectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(properties.getReadTimeout());
        return builder.baseUrl(properties.getBaseUrl()).requestFactory(factory).build();
    }

    public Evidence evidence(AssistantSubject subject, UUID documentId, int maxCharacters) {
        if (!properties.configured()) {
            throw new GroundedAnswerUnavailableException();
        }
        String correlation = RequestContext.CORRELATION_ID.isBound() ? RequestContext.CORRELATION_ID.get() : null;
        Future<Evidence> future;
        try {
            future = executor.submit(() -> {
                if (!permits.tryAcquire()) {
                    throw new GroundedAnswerUnavailableException();
                }
                try { return readEvidence(subject, documentId, maxCharacters, correlation); }
                finally { permits.release(); }
            });
        } catch (RuntimeException exception) {
            throw new GroundedAnswerUnavailableException();
        }
        try {
            return future.get(properties.getConnectTimeout().plus(properties.getReadTimeout()).toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException exception) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new GroundedAnswerUnavailableException();
        } catch (TimeoutException exception) {
            future.cancel(true);
            throw new GroundedAnswerUnavailableException();
        } catch (ExecutionException exception) {
            throw new GroundedAnswerUnavailableException();
        }
    }

    @PreDestroy
    void close() { executor.shutdownNow(); }

    private Evidence readEvidence(AssistantSubject subject, UUID documentId, int maxCharacters, String correlation) {
        try {
            var request = client.post().uri("/api/v1/internal/assistant/document-evidence")
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("X-LifeOS-Workload-Identity", properties.getWorkloadIdentity())
                    .header("X-LifeOS-Workload-Token", properties.getWorkloadToken())
                    .body(new EvidenceRequest(subject.accountId(), subject.sessionId(), subject.authenticationMethod(),
                            subject.accessTokenProof(), documentId, maxCharacters));
            if (correlation != null) { request.header("X-Correlation-ID", correlation); }
            Evidence response = request.exchange((ignored, result) -> {
                if (!result.getStatusCode().is2xxSuccessful()) {
                    throw new GroundedAnswerUnavailableException();
                }
                byte[] body = result.getBody().readNBytes(MAX_RESPONSE_BYTES + 1);
                if (body.length > MAX_RESPONSE_BYTES) {
                    throw new GroundedAnswerUnavailableException();
                }
                return mapper.readValue(body, Evidence.class);
            });
            if (response == null || !documentId.equals(response.documentId()) || response.documentVersion() == null
                    || response.documentVersion() < 0 || response.totalCharacters() == null
                    || response.totalCharacters() < 1 || response.chunks() == null || response.chunks().isEmpty()
                    || response.chunks().size() > 8) { throw new GroundedAnswerUnavailableException(); }
            int characters = 0;
            var ids = new HashSet<UUID>();
            for (int ordinal = 0; ordinal < response.chunks().size(); ordinal++) {
                Chunk chunk = response.chunks().get(ordinal);
                if (chunk == null || chunk.chunkId() == null || !ids.add(chunk.chunkId()) || chunk.text() == null
                        || chunk.ordinal() == null || chunk.ordinal() != ordinal || chunk.text().isEmpty()
                        || chunk.text().length() > 1024) { throw new GroundedAnswerUnavailableException(); }
                characters += chunk.text().length();
            }
            if (characters > maxCharacters || characters != response.totalCharacters()) {
                throw new GroundedAnswerUnavailableException();
            }
            return response;
        } catch (Exception exception) {
            throw new GroundedAnswerUnavailableException();
        }
    }
    private record EvidenceRequest(UUID subjectId, UUID sessionId, String authenticationMethod,
            String accessTokenProof, UUID documentId, int maxCharacters) {
        @Override
        public String toString() {
            return "EvidenceRequest[redacted]";
        }
    }
    public record Evidence(UUID documentId, Long documentVersion, Integer totalCharacters, List<Chunk> chunks) {
        @Override
        public String toString() {
            return "Evidence[redacted]";
        }
    }
    public record Chunk(Integer ordinal, UUID chunkId, String text) {
        @Override
        public String toString() {
            return "Chunk[redacted]";
        }
    }
}
