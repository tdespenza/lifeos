package com.lifeos.gateway.graphql;

import com.lifeos.gateway.auth.GatewayAuthenticatedSubject;
import com.lifeos.gateway.routing.GatewayUpstreamException;
import com.lifeos.gateway.routing.GatewayUpstreamResilience;
import com.lifeos.gateway.routing.GatewayUpstreamResilience.DashboardSource;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.opentelemetry.context.Context;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.StructuredTaskScope;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** Owns the fan-out, resource budgets, and composition for either dashboard transport. */
@Service
public class DashboardAggregationService {

    private static final String AVAILABLE = "AVAILABLE";
    private static final String UNAVAILABLE = "UNAVAILABLE";

    private final DashboardRestClient rest;
    private final DashboardGrpcClient grpc;
    private final GatewayUpstreamResilience resilience;
    private final ObservationRegistry observations;
    private final Duration sourceTimeout;
    private final Duration aggregateTimeout;

    public DashboardAggregationService(
            DashboardRestClient rest,
            ObjectProvider<DashboardGrpcClient> grpcProvider,
            GatewayUpstreamResilience resilience,
            ObservationRegistry observations,
            @Value("${gateway.dashboard.source-timeout}") Duration sourceTimeout,
            @Value("${gateway.dashboard.aggregate-timeout}") Duration aggregateTimeout) {
        this.rest = rest;
        this.grpc = grpcProvider.getIfAvailable();
        this.resilience = resilience;
        this.observations = observations;
        this.sourceTimeout = boundedTimeout(sourceTimeout);
        this.aggregateTimeout = boundedTimeout(aggregateTimeout);
    }

    public DashboardSnapshot aggregate(
            int periodDays, String authorization, GatewayAuthenticatedSubject subject, String correlationId)
            throws InterruptedException {
        Objects.requireNonNull(subject, "dashboard requires an authenticated subject");
        int period = Math.clamp(periodDays, 1, 90);
        long started = System.nanoTime();
        long aggregateDeadline = started + aggregateTimeout.toNanos();
        var request = grpc == null ? null : DashboardGrpcClient.request(subject, period, correlationId);
        var tasks = new SourceCall<>(DashboardSource.TASKS, deadline -> grpc == null
                ? rest.tasks(authorization, correlationId, deadline) : grpc.tasks(request, deadline));
        var calendar = new SourceCall<>(DashboardSource.CALENDAR, deadline -> grpc == null
                ? rest.calendar(authorization, correlationId, deadline) : grpc.calendar(request, deadline));
        var finance = new SourceCall<>(DashboardSource.FINANCE, deadline -> grpc == null
                ? rest.finance(authorization, correlationId, deadline) : grpc.finance(request, deadline));

        try (var scope = StructuredTaskScope.open(StructuredTaskScope.Joiner.awaitAll(),
                config -> config.withTimeout(aggregateTimeout))) {
            scope.fork(() -> tasks.run(aggregateDeadline));
            scope.fork(() -> calendar.run(aggregateDeadline));
            scope.fork(() -> finance.run(aggregateDeadline));
            scope.join();
        } catch (StructuredTaskScope.TimeoutException ignored) {
            // Closing the scope cancels and joins outstanding work. Each completed source retains its result.
        }

        var sources = List.of(tasks.status(started), calendar.status(started), finance.status(started));
        boolean complete = sources.stream().allMatch(source -> source.status().equals(AVAILABLE));
        boolean unavailable = sources.stream().allMatch(source -> source.status().equals(UNAVAILABLE));
        var status = complete ? DashboardSnapshot.AggregateStatus.COMPLETE
                : unavailable ? DashboardSnapshot.AggregateStatus.UNAVAILABLE : DashboardSnapshot.AggregateStatus.PARTIAL;
        return new DashboardSnapshot(
                Instant.now().toString(), period, status, tasks.value(), calendar.value(), finance.value(), sources);
    }

    static long remainingNanos(long deadline) throws TimeoutException {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            throw new TimeoutException();
        }
        return remaining;
    }

    private static Duration boundedTimeout(Duration timeout) {
        if (timeout.compareTo(Duration.ofMillis(1)) < 0 || timeout.compareTo(Duration.ofSeconds(10)) > 0) {
            throw new IllegalArgumentException("dashboard timeouts must be between 1ms and 10s");
        }
        return timeout;
    }

    record Observed<T>(T value, String observedAt, Exception partialFailure) {
        Observed(T value, String observedAt) {
            this(value, observedAt, null);
        }
    }

    @FunctionalInterface
    private interface Read<T> {
        Observed<T> fetch(long deadline) throws Exception;
    }

    private final class SourceCall<T> {

        private final DashboardSource source;
        private final Read<T> read;
        private final Context parentTrace = Context.current();
        private Observed<T> result;
        private DashboardSnapshot.SourceStatus status;

        SourceCall(DashboardSource source, Read<T> read) {
            this.source = source;
            this.read = read;
        }

        void run(long aggregateDeadline) {
            long started = System.nanoTime();
            long deadline = started + Math.min(sourceTimeout.toNanos(), aggregateDeadline - started);
            try (var parent = parentTrace.makeCurrent()) {
                Observation observation = Observation.start("gateway.dashboard.source", observations)
                        .lowCardinalityKeyValue("source", source.tag());
                String outcome = "failed";
                try (var trace = observation.openScope()) {
                    try (var permit = resilience.acquireDashboardSource(source)) {
                        try {
                            remainingNanos(deadline);
                            var observed = read.fetch(deadline);
                            if (observed.partialFailure() != null) {
                                // Publish completed metrics and still record the dependency failure.
                                result = observed;
                                throw observed.partialFailure();
                            }
                            remainingNanos(deadline);
                            result = observed;
                            permit.recordSuccess();
                            outcome = "available";
                        } catch (Exception exception) {
                            outcome = failureOutcome(exception, deadline);
                            if (outcome.equals("cancelled")) {
                                permit.recordAbandoned();
                            } else {
                                permit.recordFailure();
                            }
                        }
                    } catch (GatewayUpstreamException exception) {
                        outcome = exception.getFailureClass();
                    }
                } finally {
                    status = sourceStatus(started);
                    observation.lowCardinalityKeyValue("outcome", outcome).stop();
                }
            }
        }

        private String failureOutcome(Exception exception, long deadline) {
            if (exception instanceof InterruptedException || Thread.currentThread().isInterrupted()) {
                Thread.currentThread().interrupt();
                return System.nanoTime() - deadline >= 0 ? "timeout" : "cancelled";
            }
            if (exception instanceof TimeoutException || exception instanceof HttpTimeoutException
                    || (exception instanceof StatusRuntimeException rpc
                            && rpc.getStatus().getCode() == Status.Code.DEADLINE_EXCEEDED)) {
                return "timeout";
            }
            return "failed";
        }

        T value() {
            return result == null ? null : result.value();
        }

        DashboardSnapshot.SourceStatus status(long aggregateStarted) {
            return status == null ? sourceStatus(aggregateStarted) : status;
        }

        private DashboardSnapshot.SourceStatus sourceStatus(long started) {
            int elapsed = (int) Math.min(120_000, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            String availability = result == null ? UNAVAILABLE : result.partialFailure() == null ? AVAILABLE : "PARTIAL";
            return new DashboardSnapshot.SourceStatus(source.tag(), availability, elapsed,
                    result == null ? null : result.observedAt());
        }
    }
}
