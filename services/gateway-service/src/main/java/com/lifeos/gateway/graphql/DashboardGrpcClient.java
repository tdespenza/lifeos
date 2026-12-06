package com.lifeos.gateway.graphql;

import com.google.protobuf.Timestamp;
import com.lifeos.gateway.auth.GatewayAuthenticatedSubject;
import com.lifeos.gateway.graphql.DashboardAggregationService.Observed;
import com.lifeos.grpc.common.v1.RequestMetadata;
import com.lifeos.grpc.v1.CalendarMetricsServiceGrpc;
import com.lifeos.grpc.v1.DashboardCaller;
import com.lifeos.grpc.v1.FinanceMetricsServiceGrpc;
import com.lifeos.grpc.v1.ScopedDashboardRequest;
import com.lifeos.grpc.v1.TaskMetricsServiceGrpc;
import io.grpc.ClientInterceptor;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContext;
import io.grpc.stub.MetadataUtils;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import java.io.File;
import java.io.IOException;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Bounded GraphQL dashboard client for the versioned internal gRPC metrics contracts.
 *
 * <p>The client is opt-in because certificate rotation and workload tokens are deployment-owned.
 * It never forwards the end-user bearer token to an internal gRPC host; the authenticated subject
 * facts are supplied in the request and the channel carries a separate workload credential.
 */
@Component
@ConditionalOnProperty(prefix = "gateway.dashboard.grpc", name = "enabled", havingValue = "true")
public class DashboardGrpcClient implements AutoCloseable {

    private static final Metadata.Key<String> WORKLOAD_TOKEN = Metadata.Key.of(
            "x-lifeos-workload-token", Metadata.ASCII_STRING_MARSHALLER);

    private final DashboardGrpcProperties properties;
    private final ManagedChannel taskChannel;
    private final ManagedChannel calendarChannel;
    private final ManagedChannel financeChannel;

    @Autowired
    public DashboardGrpcClient(DashboardGrpcProperties properties) {
        this(properties, channels(properties));
    }

    private DashboardGrpcClient(DashboardGrpcProperties properties, Channels channels) {
        this(properties, channels.tasks(), channels.calendar(), channels.finance());
    }

    DashboardGrpcClient(DashboardGrpcProperties properties, ManagedChannel taskChannel,
            ManagedChannel calendarChannel, ManagedChannel financeChannel) {
        this.properties = properties;
        this.taskChannel = taskChannel;
        this.calendarChannel = calendarChannel;
        this.financeChannel = financeChannel;
    }

    private static Channels channels(DashboardGrpcProperties properties) {
        var task = properties.getTask();
        var calendar = properties.getCalendar();
        var finance = properties.getFinance();
        // Validate all credentials and TLS contexts before allocating the channels.
        var taskTls = tlsContext(task);
        var calendarTls = tlsContext(calendar);
        var financeTls = tlsContext(finance);
        return new Channels(channel(task, taskTls), channel(calendar, calendarTls), channel(finance, financeTls));
    }

    static DashboardRequest request(GatewayAuthenticatedSubject subject, int periodDays, String correlationId) {
        String accountId = subject.accountId().toString();
        var request = ScopedDashboardRequest.newBuilder()
                .setAccountId(accountId)
                .setTenantId(accountId)
                .setPeriodDays(periodDays);
        if (correlationId != null) {
            request.setMetadata(RequestMetadata.newBuilder().setCorrelationId(correlationId));
        }
        return new DashboardRequest(request.build(),
                new DashboardCaller(subject.sessionId(), subject.authenticationMethod(), subject.accessTokenProof()));
    }

    record DashboardRequest(ScopedDashboardRequest scope, DashboardCaller caller) {}

    Observed<DashboardSnapshot.TaskMetrics> tasks(DashboardRequest request, long deadline)
            throws TimeoutException {
        var metrics = TaskMetricsServiceGrpc.newBlockingStub(taskChannel)
                .withInterceptors(workloadInterceptor(properties.getTask().getWorkloadToken(), request.caller()))
                .withDeadlineAfter(DashboardAggregationService.remainingNanos(deadline), TimeUnit.NANOSECONDS)
                .getMetrics(request.scope());
        return new Observed<>(
                new DashboardSnapshot.TaskMetrics(
                        metrics.getTotal(), metrics.getActive(), metrics.getCompleted(), metrics.getAtLimit()),
                observedAt(metrics.hasObservedAt() ? metrics.getObservedAt() : null));
    }

    Observed<DashboardSnapshot.CalendarMetrics> calendar(DashboardRequest request, long deadline)
            throws TimeoutException {
        var metrics = CalendarMetricsServiceGrpc.newBlockingStub(calendarChannel)
                .withInterceptors(workloadInterceptor(properties.getCalendar().getWorkloadToken(), request.caller()))
                .withDeadlineAfter(DashboardAggregationService.remainingNanos(deadline), TimeUnit.NANOSECONDS)
                .getMetrics(request.scope());
        return new Observed<>(new DashboardSnapshot.CalendarMetrics(metrics.getEventCount(), "AVAILABLE", metrics.getAtLimit()),
                observedAt(metrics.hasObservedAt() ? metrics.getObservedAt() : null));
    }

    Observed<DashboardSnapshot.FinanceMetrics> finance(DashboardRequest request, long deadline)
            throws TimeoutException {
        var metrics = FinanceMetricsServiceGrpc.newBlockingStub(financeChannel)
                .withInterceptors(workloadInterceptor(properties.getFinance().getWorkloadToken(), request.caller()))
                .withDeadlineAfter(DashboardAggregationService.remainingNanos(deadline), TimeUnit.NANOSECONDS)
                .getMetrics(request.scope());
        return new Observed<>(
                new DashboardSnapshot.FinanceMetrics(metrics.getBudgetCount(), metrics.getTransactionCount(),
                        "PARTIAL".equals(metrics.getStatus()) ? "PARTIAL" : "AVAILABLE",
                        metrics.getBudgetsAtLimit(), metrics.getTransactionsAtLimit()),
                observedAt(metrics.hasObservedAt() ? metrics.getObservedAt() : null));
    }

    private static String observedAt(Timestamp timestamp) {
        // Protobuf Timestamp allows years 0001–9999 and non-negative fractional seconds.
        if (timestamp == null || timestamp.getSeconds() < -62_135_596_800L
                || timestamp.getSeconds() > 253_402_300_799L
                || timestamp.getNanos() < 0 || timestamp.getNanos() > 999_999_999) {
            return null;
        }
        return Instant.ofEpochSecond(timestamp.getSeconds(), timestamp.getNanos()).toString();
    }

    @Override
    public void close() {
        taskChannel.shutdown();
        calendarChannel.shutdown();
        financeChannel.shutdown();
        try {
            taskChannel.awaitTermination(1, TimeUnit.SECONDS);
            calendarChannel.awaitTermination(1, TimeUnit.SECONDS);
            financeChannel.awaitTermination(1, TimeUnit.SECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    private static ClientInterceptor workloadInterceptor(String workloadToken, DashboardCaller caller) {
        Metadata headers = new Metadata();
        headers.put(WORKLOAD_TOKEN, workloadToken);
        caller.writeTo(headers);
        W3CTraceContextPropagator.getInstance().inject(Context.current(), headers,
                (carrier, key, value) -> carrier.put(Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER), value));
        return MetadataUtils.newAttachHeadersInterceptor(headers);
    }

    private static ManagedChannel channel(DashboardGrpcProperties.Service service, SslContext sslContext) {
        return NettyChannelBuilder.forAddress(service.getHost(), service.getPort())
                .disableRetry()
                .maxInboundMessageSize(64 * 1024)
                .keepAliveTime(30, TimeUnit.SECONDS)
                .keepAliveTimeout(5, TimeUnit.SECONDS)
                .keepAliveWithoutCalls(false)
                .sslContext(sslContext)
                .build();
    }

    private static SslContext tlsContext(DashboardGrpcProperties.Service service) {
        validateService(service);
        try {
            return GrpcSslContexts.forClient()
                    .trustManager(new File(service.getTrustCertificateCollection()))
                    .keyManager(new File(service.getCertificateChain()), new File(service.getPrivateKey()))
                    .build();
        } catch (IOException | IllegalArgumentException exception) {
            throw new IllegalStateException("dashboard gRPC mTLS client failed to initialize");
        }
    }

    private static void validateService(DashboardGrpcProperties.Service service) {
        if (service == null
                || service.getHost() == null
                || service.getHost().isBlank()
                || service.getPort() < 1_024
                || service.getPort() > 65_535
                || !service.isTlsEnabled()
                || service.getCertificateChain().isBlank()
                || service.getPrivateKey().isBlank()
                || service.getTrustCertificateCollection().isBlank()
                || service.getWorkloadToken().isBlank()) {
            throw new IllegalStateException(
                    "enabled dashboard gRPC requires mTLS files and a workload token for every source");
        }
    }

    private record Channels(ManagedChannel tasks, ManagedChannel calendar, ManagedChannel finance) {}
}
