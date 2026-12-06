package com.lifeos.gateway.graphql;

import static com.lifeos.gateway.graphql.DashboardGraphQlContractTest.CORRELATION;
import static com.lifeos.gateway.graphql.DashboardGraphQlContractTest.OTHER_ACCOUNT;
import static com.lifeos.gateway.graphql.DashboardGraphQlContractTest.OTHER_TOKEN;
import static com.lifeos.gateway.graphql.DashboardGraphQlContractTest.SUBJECT;
import static com.lifeos.gateway.graphql.DashboardGraphQlContractTest.TOKEN;
import static com.lifeos.gateway.graphql.DashboardGraphQlContractTest.V1;
import static com.lifeos.gateway.graphql.DashboardGraphQlContractTest.assertAvailability;
import static com.lifeos.gateway.graphql.DashboardGraphQlContractTest.source;
import static com.lifeos.gateway.graphql.DashboardGraphQlContractTest.subject;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.Timestamp;
import com.lifeos.gateway.auth.GatewayAuthenticationClient;
import com.lifeos.gateway.ratelimit.GatewayRateLimiter;
import com.lifeos.grpc.v1.CalendarMetrics;
import com.lifeos.grpc.v1.CalendarMetricsServiceGrpc;
import com.lifeos.grpc.v1.FinanceMetrics;
import com.lifeos.grpc.v1.FinanceMetricsServiceGrpc;
import com.lifeos.grpc.v1.ScopedDashboardRequest;
import com.lifeos.grpc.v1.TaskMetrics;
import com.lifeos.grpc.v1.TaskMetricsServiceGrpc;
import io.grpc.BindableService;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {
    "gateway.authentication.workload-token=test-only-gateway-workload-token",
    "gateway.rate-limit.key-secret=test-only-rate-limit-secret",
    "gateway.dashboard.grpc.enabled=true",
    "gateway.dashboard.source-timeout=2s",
    "gateway.dashboard.aggregate-timeout=800ms",
    "management.tracing.export.otlp.enabled=false"
})
@AutoConfigureMockMvc
class DashboardGrpcGraphQlIntegrationTest {

    private static final Map<String, String> WORKLOADS = Map.of(
            "tasks", "synthetic-task-workload",
            "calendar", "synthetic-calendar-workload",
            "finance", "synthetic-finance-workload");
    private static final String ACCOUNT = SUBJECT.accountId().toString();
    private static final Map<Scope, Counts> DATA = Map.of(
            new Scope(ACCOUNT, ACCOUNT), new Counts(5, 2, 1, 4, 3, 7),
            new Scope(OTHER_ACCOUNT, OTHER_ACCOUNT), new Counts(8, 5, 2, 9, 6, 12));
    private static final Timestamp OBSERVED = Timestamp.newBuilder().setSeconds(1_700_000_000L).build();
    private static final Context.Key<Metadata> HEADERS = Context.key("test-source-headers");
    private static final ConcurrentLinkedQueue<SourceRequest> CALLS = new ConcurrentLinkedQueue<>();

    private static final List<Server> SERVERS = new ArrayList<>();
    private static volatile CountDownLatch financeCancelled;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper json;

    @TestBean
    private DashboardGrpcClient dashboardGrpcClient;

    @MockitoBean
    private GatewayAuthenticationClient authenticationClient;

    @MockitoBean
    private GatewayRateLimiter rateLimiter;

    static DashboardGrpcClient dashboardGrpcClient() throws IOException {
        var task = startSource(new TaskMetricsServiceGrpc.TaskMetricsServiceImplBase() {
            @Override
            public void getMetrics(ScopedDashboardRequest request, StreamObserver<TaskMetrics> response) {
                capture("tasks", request);
                var counts = counts(request);
                response.onNext(TaskMetrics.newBuilder().setTotal(counts.tasks()).setActive(counts.active())
                        .setCompleted(counts.completed()).setObservedAt(OBSERVED).build());
                response.onCompleted();
            }
        });
        var calendar = startSource(new CalendarMetricsServiceGrpc.CalendarMetricsServiceImplBase() {
            @Override
            public void getMetrics(ScopedDashboardRequest request, StreamObserver<CalendarMetrics> response) {
                capture("calendar", request);
                response.onNext(CalendarMetrics.newBuilder().setEventCount(counts(request).events())
                        .setObservedAt(OBSERVED.toBuilder().setNanos(-1)).build());
                response.onCompleted();
            }
        });
        var finance = startSource(new FinanceMetricsServiceGrpc.FinanceMetricsServiceImplBase() {
            @Override
            public void getMetrics(ScopedDashboardRequest request, StreamObserver<FinanceMetrics> response) {
                capture("finance", request);
                var cancelled = financeCancelled;
                if (cancelled != null) {
                    ((ServerCallStreamObserver<FinanceMetrics>) response).setOnCancelHandler(cancelled::countDown);
                    return;
                }
                var counts = counts(request);
                response.onNext(FinanceMetrics.newBuilder().setBudgetCount(counts.budgets())
                        .setTransactionCount(counts.transactions()).build());
                response.onCompleted();
            }
        });
        var properties = new DashboardGrpcProperties();
        properties.getTask().setWorkloadToken(WORKLOADS.get("tasks"));
        properties.getCalendar().setWorkloadToken(WORKLOADS.get("calendar"));
        properties.getFinance().setWorkloadToken(WORKLOADS.get("finance"));
        return new DashboardGrpcClient(properties, task, calendar, finance);
    }

    @BeforeEach
    void authenticate() {
        when(authenticationClient.authenticate(TOKEN)).thenReturn(SUBJECT);
        when(authenticationClient.authenticate(OTHER_TOKEN)).thenReturn(subject(OTHER_ACCOUNT));
        CALLS.clear();
    }

    @AfterAll
    static void stop() throws InterruptedException {
        SERVERS.forEach(Server::shutdownNow);
        for (Server server : SERVERS) {
            assertThat(server.awaitTermination(2, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void grpcReceivesExactlyOneCallPerSourceForEachAuthenticatedSubject() throws Exception {
        var first = dashboard(TOKEN);
        var second = dashboard(OTHER_TOKEN);
        assertThat(first.path("status").asText()).isEqualTo("COMPLETE");
        assertThat(second.path("status").asText()).isEqualTo("COMPLETE");
        assertCounts(first, DATA.get(new Scope(ACCOUNT, ACCOUNT)));
        assertCounts(second, DATA.get(new Scope(OTHER_ACCOUNT, OTHER_ACCOUNT)));
        assertAvailability(first);
        assertAvailability(second);
        assertThat(source(first, "tasks").path("observedAt").asText()).isEqualTo("2023-11-14T22:13:20Z");
        assertThat(source(first, "calendar").path("observedAt").isNull()).isTrue();
        assertThat(source(first, "finance").path("observedAt").isNull()).isTrue();
        assertThat(CALLS).hasSize(6);
        for (String account : List.of(SUBJECT.accountId().toString(), OTHER_ACCOUNT)) {
            assertThat(CALLS.stream().filter(call -> call.request().getAccountId().equals(account)))
                    .extracting(SourceRequest::source).containsExactlyInAnyOrder("tasks", "calendar", "finance");
        }
        assertThat(CALLS).allSatisfy(call -> {
            assertThat(call.request().getTenantId()).isEqualTo(call.request().getAccountId());
            assertThat(call.request().getPeriodDays()).isEqualTo(90);
            assertThat(call.request().getMetadata().getCorrelationId()).isEqualTo(CORRELATION);
            assertThat(call.workload()).isEqualTo(WORKLOADS.get(call.source()));
            assertThat(call.authorization()).isNull();
            assertThat(call.traceparent()).matches("^00-[0-9a-f]{32}-[0-9a-f]{16}-0[0-3]$");
            assertThat(call.deadlineRemaining()).isNotNull().isPositive().isLessThanOrEqualTo(Duration.ofMillis(800));
        });
    }

    @Test
    void grpcDeadlineCancelsOnlySlowSourceAndPreservesCompletedResults() throws Exception {
        var cancellation = new CountDownLatch(1);
        financeCancelled = cancellation;
        try {
            var partial = dashboard(TOKEN);
            assertThat(partial.path("status").asText()).isEqualTo("PARTIAL");
            assertThat(partial.path("tasks").path("total").asInt()).isEqualTo(5);
            assertThat(partial.path("calendar").path("eventCount").asInt()).isEqualTo(4);
            assertAvailability(partial, "finance");
            assertThat(cancellation.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(CALLS).hasSize(3);
            assertThat(CALLS).allSatisfy(call ->
                    assertThat(call.deadlineRemaining()).isNotNull().isPositive().isLessThanOrEqualTo(Duration.ofMillis(800)));
        } finally {
            financeCancelled = null;
        }
    }

    private JsonNode dashboard(String token) throws Exception {
        var initial = mvc.perform(post("/graphql").contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.AUTHORIZATION, token).header("X-Correlation-ID", CORRELATION).content(V1)).andReturn();
        var reply = initial.getRequest().isAsyncStarted() ? mvc.perform(asyncDispatch(initial)).andReturn() : initial;
        assertThat(reply.getResponse().getStatus()).isEqualTo(200);
        var body = reply.getResponse().getContentAsString();
        assertThat(body).doesNotContain(WORKLOADS.values().toArray(String[]::new))
                .doesNotContain(TOKEN, OTHER_TOKEN, ACCOUNT, OTHER_ACCOUNT);
        return json.readTree(body).path("data").path("dashboard");
    }

    private static void assertCounts(JsonNode dashboard, Counts counts) {
        assertThat(dashboard.at("/tasks/total").asInt()).isEqualTo(counts.tasks());
        assertThat(dashboard.at("/tasks/active").asInt()).isEqualTo(counts.active());
        assertThat(dashboard.at("/tasks/completed").asInt()).isEqualTo(counts.completed());
        assertThat(dashboard.at("/calendar/eventCount").asInt()).isEqualTo(counts.events());
        assertThat(dashboard.at("/finance/budgetCount").asInt()).isEqualTo(counts.budgets());
        assertThat(dashboard.at("/finance/transactionCount").asInt()).isEqualTo(counts.transactions());
    }

    private static Counts counts(ScopedDashboardRequest request) {
        return DATA.getOrDefault(new Scope(request.getAccountId(), request.getTenantId()), Counts.EMPTY);
    }

    private record Scope(String account, String tenant) {}

    private record Counts(int tasks, int active, int completed, int events, int budgets, int transactions) {
        private static final Counts EMPTY = new Counts(0, 0, 0, 0, 0, 0);
    }

    private static ManagedChannel startSource(BindableService service) throws IOException {
        String name = InProcessServerBuilder.generateName();
        SERVERS.add(InProcessServerBuilder.forName(name).directExecutor().intercept(new CaptureMetadata())
                .addService(service).build().start());
        return InProcessChannelBuilder.forName(name).directExecutor().disableRetry().build();
    }

    private static void capture(String source, ScopedDashboardRequest request) {
        Metadata headers = HEADERS.get();
        var deadline = Context.current().getDeadline();
        CALLS.add(new SourceRequest(source, request, headers.get(metadataKey("x-lifeos-workload-token")),
                headers.get(metadataKey("authorization")), headers.get(metadataKey("traceparent")),
                deadline == null ? null : Duration.ofNanos(deadline.timeRemaining(TimeUnit.NANOSECONDS))));
    }

    private static Metadata.Key<String> metadataKey(String key) {
        return Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER);
    }

    private static final class CaptureMetadata implements ServerInterceptor {

        @Override
        public <Q, R> ServerCall.Listener<Q> interceptCall(
                ServerCall<Q, R> call, Metadata headers, ServerCallHandler<Q, R> next) {
            return Contexts.interceptCall(Context.current().withValue(HEADERS, headers), call, headers, next);
        }
    }

    private record SourceRequest(String source, ScopedDashboardRequest request, String workload,
                                 String authorization, String traceparent, Duration deadlineRemaining) {}
}
