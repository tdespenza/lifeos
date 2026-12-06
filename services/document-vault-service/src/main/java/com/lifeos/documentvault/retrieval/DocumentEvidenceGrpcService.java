package com.lifeos.documentvault.retrieval;

import com.lifeos.documentvault.authorization.DocumentVaultAuthenticationFailure;
import com.lifeos.documentvault.observability.RequestContext;
import com.lifeos.grpc.document.v1.DocumentEvidenceContract;
import com.lifeos.grpc.document.v1.DocumentEvidenceTransport;
import com.lifeos.grpc.document.v1.DocumentRetrievalServiceGrpc;
import com.lifeos.grpc.document.v1.ResolveCandidatesRequest;
import com.lifeos.grpc.document.v1.ResolveCandidatesResponse;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Deadline;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.transport.ReceiverContext;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** The Netty host requires mutual TLS before this interceptor verifies the assistant credential. */
final class DocumentEvidenceGrpcService extends DocumentRetrievalServiceGrpc.DocumentRetrievalServiceImplBase
        implements ServerInterceptor {

    private static final Context.Key<Metadata> TRANSPORT = Context.key("document-evidence-transport");

    private final byte[] workloadToken;
    private final DocumentEvidenceService evidence;
    private final ObservationRegistry observations;
    private final Semaphore permits = new Semaphore(8);

    DocumentEvidenceGrpcService(String workloadToken, DocumentEvidenceService evidence, ObservationRegistry observations) {
        this.workloadToken = workloadToken.getBytes(StandardCharsets.UTF_8);
        this.evidence = evidence;
        this.observations = observations;
    }

    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
            ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
        String token = headers.get(DocumentEvidenceTransport.WORKLOAD_TOKEN);
        if (token == null || !MessageDigest.isEqual(workloadToken, token.getBytes(StandardCharsets.UTF_8))) {
            call.close(Status.UNAUTHENTICATED, new Metadata());
            return new ServerCall.Listener<>() {};
        }
        return Contexts.interceptCall(Context.current().withValue(TRANSPORT, headers), call, headers, next);
    }

    @Override
    public void resolveCandidates(ResolveCandidatesRequest request, StreamObserver<ResolveCandidatesResponse> reply) {
        String correlationId;
        try {
            DocumentEvidenceContract.validateRequest(request);
            String requestedId = request.getMetadata().getCorrelationId();
            correlationId = requestedId.isEmpty() ? UUID.randomUUID().toString()
                    : DocumentEvidenceContract.canonicalId(requestedId).toString();
        } catch (IllegalArgumentException ignored) {
            reply.onError(Status.INVALID_ARGUMENT.asRuntimeException());
            return;
        }
        var carrier = new ReceiverContext<Metadata>(
                (headers, key) -> headers.get(DocumentEvidenceTransport.asciiHeader(key)));
        carrier.setCarrier(TRANSPORT.get());
        var observation = Observation.start("lifeos.document_vault.evidence", () -> carrier, observations);
        String outcome = "unavailable";
        boolean acquired = permits.tryAcquire();
        try (var scope = observation.openScope()) {
            if (!acquired) {
                throw Status.RESOURCE_EXHAUSTED.asRuntimeException();
            }
            var budget = Deadline.after(5, TimeUnit.SECONDS);
            var inbound = Context.current().getDeadline();
            Deadline deadline = inbound == null ? budget : inbound.minimum(budget);
            var response = ScopedValue.where(RequestContext.CORRELATION_ID, correlationId).call(() ->
                    evidence.resolve(carrier.getCarrier().get(DocumentEvidenceTransport.AUTHORIZATION),
                            request.getCandidatesList(), deadline));
            reply.onNext(response);
            reply.onCompleted();
            outcome = "success";
        } catch (DocumentVaultAuthenticationFailure ignored) {
            outcome = "denied";
            reply.onError(Status.UNAUTHENTICATED.asRuntimeException());
        } catch (StatusRuntimeException exception) {
            reply.onError(exception.getStatus().getCode().toStatus().asRuntimeException());
        } catch (RuntimeException ignored) {
            reply.onError(Status.UNAVAILABLE.asRuntimeException());
        } finally {
            if (acquired) {
                permits.release();
            }
            observation.lowCardinalityKeyValue("outcome", outcome).stop();
        }
    }
}
