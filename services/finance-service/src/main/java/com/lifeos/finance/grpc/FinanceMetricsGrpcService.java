package com.lifeos.finance.grpc;

import com.google.protobuf.Timestamp;
import com.lifeos.finance.authorization.FinanceAuthorizationDenied;
import com.lifeos.finance.authorization.FinanceSubject;
import com.lifeos.finance.service.FinanceManagementService;
import com.lifeos.grpc.v1.DashboardCaller;
import com.lifeos.grpc.v1.DashboardRequestValidator;
import com.lifeos.grpc.v1.FinanceMetrics;
import com.lifeos.grpc.v1.FinanceMetricsServiceGrpc;
import com.lifeos.grpc.v1.ScopedDashboardRequest;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.time.Instant;
import org.springframework.stereotype.Service;

/** Exposes the same authorized dashboard projection as the REST producer. */
@Service
public class FinanceMetricsGrpcService extends FinanceMetricsServiceGrpc.FinanceMetricsServiceImplBase {

    private final FinanceManagementService service;

    public FinanceMetricsGrpcService(FinanceManagementService service) {
        this.service = service;
    }

    @Override
    public void getMetrics(ScopedDashboardRequest request, StreamObserver<FinanceMetrics> observer) {
        try {
            var account = DashboardRequestValidator.personalAccountId(request);
            var caller = DashboardCaller.current();
            var subject = new FinanceSubject(account, caller.sessionId(), caller.authenticationMethod(), caller.accessTokenProof());
            var budgets = service.dashboardBudgets(subject);
            var response = FinanceMetrics.newBuilder().setBudgetCount(budgets.count())
                    .setBudgetsAtLimit(budgets.atLimit()).setStatus("PARTIAL");
            try {
                var transactions = service.dashboardTransactions(subject);
                response.setTransactionCount(transactions.count()).setTransactionsAtLimit(transactions.atLimit())
                        .setStatus("ok");
            } catch (RuntimeException exception) {
                // The budget projection has already succeeded.
            }
            var now = Instant.now();
            observer.onNext(response.setObservedAt(
                    Timestamp.newBuilder().setSeconds(now.getEpochSecond()).setNanos(now.getNano())).build());
            observer.onCompleted();
        } catch (IllegalArgumentException exception) {
            observer.onError(Status.INVALID_ARGUMENT.asRuntimeException());
        } catch (FinanceAuthorizationDenied exception) {
            observer.onError(Status.PERMISSION_DENIED.asRuntimeException());
        } catch (StatusRuntimeException exception) {
            observer.onError(exception.getStatus().getCode().toStatus().asRuntimeException());
        } catch (RuntimeException exception) {
            observer.onError(Status.UNAVAILABLE.asRuntimeException());
        }
    }
}
