package com.lifeos.calendar.grpc;

import com.google.protobuf.Timestamp;
import com.lifeos.calendar.authorization.CalendarAuthorizationDenied;
import com.lifeos.calendar.authorization.CalendarSubject;
import com.lifeos.calendar.service.CalendarManagementService;
import com.lifeos.grpc.v1.CalendarMetrics;
import com.lifeos.grpc.v1.CalendarMetricsServiceGrpc;
import com.lifeos.grpc.v1.DashboardCaller;
import com.lifeos.grpc.v1.DashboardRequestValidator;
import com.lifeos.grpc.v1.ScopedDashboardRequest;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.time.Instant;
import org.springframework.stereotype.Service;

/** Exposes the same authorized dashboard projection as the REST producer. */
@Service
public class CalendarMetricsGrpcService extends CalendarMetricsServiceGrpc.CalendarMetricsServiceImplBase {

    private final CalendarManagementService service;

    public CalendarMetricsGrpcService(CalendarManagementService service) {
        this.service = service;
    }

    @Override
    public void getMetrics(ScopedDashboardRequest request, StreamObserver<CalendarMetrics> observer) {
        try {
            var account = DashboardRequestValidator.personalAccountId(request);
            var caller = DashboardCaller.current();
            var subject = new CalendarSubject(account, caller.sessionId(), caller.authenticationMethod(), caller.accessTokenProof());
            var sample = service.dashboardEventCount(subject);
            var response = CalendarMetrics.newBuilder().setEventCount(sample.count()).setAtLimit(sample.atLimit())
                    .setStatus("ok");
            var now = Instant.now();
            observer.onNext(response.setObservedAt(
                    Timestamp.newBuilder().setSeconds(now.getEpochSecond()).setNanos(now.getNano())).build());
            observer.onCompleted();
        } catch (IllegalArgumentException exception) {
            observer.onError(Status.INVALID_ARGUMENT.asRuntimeException());
        } catch (CalendarAuthorizationDenied exception) {
            observer.onError(Status.PERMISSION_DENIED.asRuntimeException());
        } catch (StatusRuntimeException exception) {
            observer.onError(exception.getStatus().getCode().toStatus().asRuntimeException());
        } catch (RuntimeException exception) {
            observer.onError(Status.UNAVAILABLE.asRuntimeException());
        }
    }
}
