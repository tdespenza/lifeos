package com.lifeos.assistant.retrieval;

import com.lifeos.assistant.observability.RequestContext;
import com.lifeos.grpc.common.v1.RequestMetadata;
import com.lifeos.grpc.document.v1.DocumentCandidate;
import com.lifeos.grpc.document.v1.DocumentEvidenceContract;
import com.lifeos.grpc.document.v1.DocumentEvidenceTransport;
import com.lifeos.grpc.document.v1.DocumentRetrievalServiceGrpc.DocumentRetrievalServiceBlockingStub;
import com.lifeos.grpc.document.v1.ResolveCandidatesRequest;
import com.lifeos.grpc.document.v1.VerifiedDocumentExcerpt;
import io.grpc.Metadata;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.transport.SenderContext;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class AssistantVaultEvidenceClient {

    private final ObjectProvider<DocumentRetrievalServiceBlockingStub> stubs;
    private final String workloadToken;
    private final ObservationRegistry observations;
    private final Semaphore permits = new Semaphore(16);

    public AssistantVaultEvidenceClient(
            ObjectProvider<DocumentRetrievalServiceBlockingStub> stubs,
            @Value("${assistant.document-evidence-grpc.workload-token:}") String workloadToken,
            ObservationRegistry observations) {
        this.stubs = stubs;
        this.workloadToken = workloadToken;
        this.observations = observations;
    }

    List<VerifiedDocumentExcerpt> resolve(String bearer, List<DocumentCandidate> candidates) {
        if (candidates.isEmpty()) {
            return List.of();
        }
        Metadata headers = new Metadata();
        var carrier = new SenderContext<Metadata>(
                (metadata, key, value) -> metadata.put(DocumentEvidenceTransport.asciiHeader(key), value));
        carrier.setCarrier(headers);
        var observation = Observation.start("lifeos.assistant.grounding.vault", () -> carrier, observations);
        String outcome = "unavailable";
        boolean acquired = permits.tryAcquire();
        try (var scope = observation.openScope()) {
            var stub = stubs.getIfAvailable();
            if (!acquired || stub == null || bearer == null || bearer.length() > 8192) {
                throw new GroundedAnswerUnavailableException();
            }
            headers.put(DocumentEvidenceTransport.WORKLOAD_TOKEN, workloadToken);
            headers.put(DocumentEvidenceTransport.AUTHORIZATION, bearer);
            var request = ResolveCandidatesRequest.newBuilder()
                    .setMetadata(RequestMetadata.newBuilder().setCorrelationId(
                            RequestContext.CORRELATION_ID.orElse("")))
                    .addAllCandidates(candidates)
                    .build();
            var response = stub.withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
                    .withDeadlineAfter(5, TimeUnit.SECONDS)
                    .resolveCandidates(request);
            DocumentEvidenceContract.validateResponse(request, response);
            outcome = "success";
            return response.getExcerptsList();
        } catch (IllegalArgumentException | StatusRuntimeException ignored) {
            throw new GroundedAnswerUnavailableException();
        } finally {
            if (acquired) {
                permits.release();
            }
            observation.lowCardinalityKeyValue("outcome", outcome).stop();
        }
    }
}
