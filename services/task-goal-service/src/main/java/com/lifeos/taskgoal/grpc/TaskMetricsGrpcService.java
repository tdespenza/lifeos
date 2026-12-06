package com.lifeos.taskgoal.grpc;

import com.google.protobuf.Timestamp;
import com.lifeos.grpc.v1.DashboardCaller;
import com.lifeos.grpc.v1.DashboardRequestValidator;
import com.lifeos.grpc.v1.ScopedDashboardRequest;
import com.lifeos.grpc.v1.TaskMetrics;
import com.lifeos.grpc.v1.TaskMetricsServiceGrpc;
import com.lifeos.taskgoal.authorization.TaskAuthorizationDenied;
import com.lifeos.taskgoal.authorization.TaskSubject;
import com.lifeos.taskgoal.task.TaskService;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.time.Instant;
import org.springframework.stereotype.Service;

/** Exposes the same authorized dashboard projection as the REST producer. */
@Service
public class TaskMetricsGrpcService extends TaskMetricsServiceGrpc.TaskMetricsServiceImplBase {

    private final TaskService service;

    public TaskMetricsGrpcService(TaskService service) {
        this.service = service;
    }

    @Override
    public void getMetrics(ScopedDashboardRequest request, StreamObserver<TaskMetrics> observer) {
        try {
            var account = DashboardRequestValidator.personalAccountId(request);
            var caller = DashboardCaller.current();
            var subject = new TaskSubject(account, caller.sessionId(), caller.authenticationMethod(), caller.accessTokenProof());
            var sample = service.dashboard(subject);
            var response = TaskMetrics.newBuilder().setTotal(sample.total()).setActive(sample.active())
                    .setCompleted(sample.completed()).setAtLimit(sample.atLimit());
            var now = Instant.now();
            observer.onNext(response.setObservedAt(
                    Timestamp.newBuilder().setSeconds(now.getEpochSecond()).setNanos(now.getNano())).build());
            observer.onCompleted();
        } catch (IllegalArgumentException exception) {
            observer.onError(Status.INVALID_ARGUMENT.asRuntimeException());
        } catch (TaskAuthorizationDenied exception) {
            observer.onError(Status.PERMISSION_DENIED.asRuntimeException());
        } catch (StatusRuntimeException exception) {
            observer.onError(exception.getStatus().getCode().toStatus().asRuntimeException());
        } catch (RuntimeException exception) {
            observer.onError(Status.UNAVAILABLE.asRuntimeException());
        }
    }
}
