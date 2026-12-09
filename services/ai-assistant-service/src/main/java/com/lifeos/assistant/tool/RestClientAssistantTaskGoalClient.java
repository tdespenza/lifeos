package com.lifeos.assistant.tool;

import com.lifeos.assistant.authorization.AssistantSubject;
import com.lifeos.assistant.config.AssistantTaskGoalToolProperties;
import com.lifeos.assistant.observability.RequestContext;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

/** Workload-authenticated, non-retrying Task/Goal adapter for confirmed mutations and planning facts. */
final class RestClientAssistantTaskGoalClient implements AssistantTaskGoalClient {

    private static final String PATH = "/api/v1/internal/assistant/tasks";
    private static final String PLANNING_PATH = "/api/v1/internal/assistant/planning-snapshot";
    private static final String GOAL_PATH = "/api/v1/internal/assistant/goals";
    private static final String WORKLOAD_IDENTITY = "X-LifeOS-Workload-Identity";
    private static final String WORKLOAD_TOKEN = "X-LifeOS-Workload-Token";

    private final RestClient restClient;
    private final AssistantTaskGoalToolProperties properties;
    private final Semaphore permits;

    RestClientAssistantTaskGoalClient(
            RestClient restClient, AssistantTaskGoalToolProperties properties, Semaphore permits) {
        this.restClient = restClient;
        this.properties = properties;
        this.permits = permits;
    }

    @Override
    public TaskCreationResult createTask(
            AssistantSubject subject, String title, Integer priority, Instant dueAt, String idempotencyKey) {
        return mutate(PATH, new AssistantMutationRequest(subject, title, priority, dueAt),
                idempotencyKey, TaskCreationResult.class);
    }

    @Override
    public TaskCreationResult createGoal(
            AssistantSubject subject, String title, Integer priority, Instant dueAt, String idempotencyKey) {
        GoalCreationResponse response = mutate(GOAL_PATH, new AssistantMutationRequest(subject, title, priority, dueAt),
                idempotencyKey, GoalCreationResponse.class);
        return new TaskCreationResult(
                response.id(), response.title(), response.status(), response.version(), response.createdAt(),
                response.updatedAt(), response.completedAt(), null, response.priority(), response.dueAt());
    }

    private <T> T mutate(String path, AssistantMutationRequest command, String idempotencyKey, Class<T> responseType) {
        if (!properties.configured() || !permits.tryAcquire()) {
            throw AssistantTaskToolException.notDispatched(null);
        }
        try {
            RestClient.RequestBodySpec request = mutationRequest(path, command, idempotencyKey);
            T response;
            try {
                response = request.retrieve().body(responseType);
            } catch (RestClientResponseException exception) {
                throw taskGoalRejection(exception);
            } catch (RuntimeException exception) {
                throw AssistantTaskToolException.indeterminate(exception);
            }
            if (response == null) {
                throw AssistantTaskToolException.indeterminate(null);
            }
            return response;
        } finally {
            permits.release();
        }
    }

    private RestClient.RequestBodySpec mutationRequest(
            String path, AssistantMutationRequest command, String idempotencyKey) {
        try {
            RestClient.RequestBodySpec request = restClient.post()
                    .uri(path)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header(WORKLOAD_IDENTITY, properties.getWorkloadIdentity())
                    .header(WORKLOAD_TOKEN, properties.getWorkloadToken())
                    .header(AssistantToolIdempotencyKey.HEADER_NAME, idempotencyKey)
                    .body(command);
            if (RequestContext.CORRELATION_ID.isBound()) {
                request.header("X-Correlation-ID", RequestContext.CORRELATION_ID.get());
            }
            return request;
        } catch (RuntimeException exception) {
            throw AssistantTaskToolException.notDispatched(exception);
        }
    }

    private static AssistantTaskToolException taskGoalRejection(RestClientResponseException exception) {
        // Internal mutation endpoints reject invalid requests, denied subjects and key conflicts before writing.
        return switch (exception.getStatusCode().value()) {
            case 400 -> AssistantTaskToolException.rejected();
            case 401, 403 -> AssistantTaskToolException.denied();
            case 409 -> AssistantTaskToolException.idempotencyConflict();
            default -> AssistantTaskToolException.indeterminate(exception);
        };
    }

    @Override
    public PlanningSnapshot planningSnapshot(AssistantSubject subject, int maxResults) {
        if (!properties.configured() || !permits.tryAcquire()) {
            throw AssistantTaskToolException.notDispatched(null);
        }
        try {
            RestClient.RequestBodySpec request = restClient.post()
                    .uri(PLANNING_PATH)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header(WORKLOAD_IDENTITY, properties.getWorkloadIdentity())
                    .header(WORKLOAD_TOKEN, properties.getWorkloadToken())
                    .body(new PlanningSnapshotRequest(
                            subject.accountId(),
                            subject.sessionId(),
                            subject.authenticationMethod(),
                            subject.accessTokenProof(),
                            maxResults));
            if (RequestContext.CORRELATION_ID.isBound()) {
                request.header("X-Correlation-ID", RequestContext.CORRELATION_ID.get());
            }
            return request.retrieve().body(PlanningSnapshot.class);
        } catch (RestClientResponseException exception) {
            throw taskGoalRejection(exception);
        } catch (RuntimeException exception) {
            throw AssistantTaskToolException.indeterminate(exception);
        } finally {
            permits.release();
        }
    }

    private record AssistantMutationRequest(
            UUID subjectId,
            UUID sessionId,
            String authenticationMethod,
            String accessTokenProof,
            String title,
            Integer priority,
            Instant dueAt) {

        AssistantMutationRequest(AssistantSubject subject, String title, Integer priority, Instant dueAt) {
            this(subject.accountId(), subject.sessionId(), subject.authenticationMethod(),
                    subject.accessTokenProof(), title, priority, dueAt);
        }
    }

    private record GoalCreationResponse(
            UUID id, String title, String status, long version, Instant createdAt, Instant updatedAt,
            Instant completedAt, Instant archivedAt, int priority, Instant dueAt) {}

    private record PlanningSnapshotRequest(
            UUID subjectId,
            UUID sessionId,
            String authenticationMethod,
            String accessTokenProof,
            int maxResults) {
    }

}
