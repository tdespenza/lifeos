package com.lifeos.gateway.graphql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.notNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lifeos.gateway.auth.GatewayAuthenticatedSubject;
import com.lifeos.gateway.auth.GatewayAuthenticationClient;
import com.lifeos.gateway.auth.GatewayAuthenticationFailureException;
import com.lifeos.gateway.ratelimit.GatewayRateLimitExceededException;
import com.lifeos.gateway.ratelimit.GatewayRateLimiter;
import com.lifeos.gateway.routing.GatewayUpstreamResilience;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.URI;
import java.net.UnixDomainSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.graphql.MediaTypes;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT, properties = {
    "LIFEOS_GATEWAY_TASK_GOAL_UPSTREAM=https://dashboard-task.invalid",
    "LIFEOS_GATEWAY_CALENDAR_UPSTREAM=https://dashboard-calendar.invalid",
    "LIFEOS_GATEWAY_FINANCE_UPSTREAM=https://dashboard-finance.invalid",
    "gateway.authentication.workload-token=test-only-gateway-workload-token",
    "gateway.rate-limit.key-secret=test-only-rate-limit-secret",
    "gateway.dashboard.source-timeout=1200ms",
    "gateway.dashboard.aggregate-timeout=500ms",
    "gateway.upstream.bulkhead.max-concurrent-requests=${LIFEOS_GATEWAY_UPSTREAM_MAX_CONCURRENT_REQUESTS:1}",
    "management.server.port=8080",
    "server.port=8080",
    "management.health.redis.enabled=false",
    "management.tracing.export.otlp.enabled=false"
})
@AutoConfigureMockMvc
@ContextConfiguration(initializers = DashboardGraphQlContractTest.SameSocketManagement.class)
@Import(DashboardGraphQlContractTest.LocalSocketConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
class DashboardGraphQlContractTest {

    static final String TOKEN = "Bearer dashboard-token-synthetic";
    static final String OTHER_TOKEN = "Bearer another-dashboard-token-synthetic";
    static final String OTHER_ACCOUNT = "00000000-0000-4000-8000-000000000002";
    static final String CORRELATION = "00000000-0000-4000-8000-000000000123";
    static final String V1 = """
            {"operationId":"DashboardV1","variables":{"periodDays":999}}""";
    static final GatewayAuthenticatedSubject SUBJECT = subject("00000000-0000-4000-8000-000000000001");
    private static final String TASKS = "/api/v1/tasks/dashboard";
    private static final String EVENTS = "/api/v1/calendar/events/dashboard";
    private static final String BUDGETS = "/api/v1/finance/budgets/dashboard";
    private static final String TRANSACTIONS = "/api/v1/finance/transactions/dashboard";
    private static final URI TASK_ORIGIN = URI.create("https://dashboard-task.invalid");
    private static final URI CALENDAR_ORIGIN = URI.create("https://dashboard-calendar.invalid");
    private static final URI FINANCE_ORIGIN = URI.create("https://dashboard-finance.invalid");
    private static final String SOURCE_DETAIL = "synthetic-private-source-detail";
    private static final RestFixture SOURCES = new RestFixture();

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper json;

    @Autowired
    private MeterRegistry meters;

    @Autowired
    private SocketDirectory socket;

    @Autowired
    private GatewayUpstreamResilience resilience;

    @Autowired
    private ObservationRegistry observations;

    @Autowired
    private ObjectProvider<DashboardGrpcClient> grpc;

    @Autowired
    private DashboardRestClient dashboardRestClient;

    @TestBean
    private HttpClient dashboardHttpClient;

    @MockitoBean
    private GatewayAuthenticationClient authenticationClient;

    @MockitoBean
    private GatewayRateLimiter rateLimiter;

    static HttpClient dashboardHttpClient() {
        return SOURCES.client();
    }

    @BeforeEach
    void authenticate() {
        when(authenticationClient.authenticate(TOKEN)).thenReturn(SUBJECT);
        when(authenticationClient.authenticate(OTHER_TOKEN)).thenReturn(subject(OTHER_ACCOUNT));
        when(authenticationClient.authenticate(null)).thenThrow(new GatewayAuthenticationFailureException());
    }

    @AfterEach
    void clearFixture() {
        SOURCES.calls.clear();
        SOURCES.behaviors.clear();
    }

    @Test
    void persistedPostPreservesScopeAndReturnsAllSources() throws Exception {
        var firstReply = postDashboard(V1, TOKEN);
        assertThat(firstReply.getResponse().getStatus()).isEqualTo(200);
        assertThat(firstReply.getResponse().getHeader("X-Correlation-ID")).isEqualTo(CORRELATION);
        var first = dashboard(firstReply);
        assertThat(first.path("periodDays").asInt()).isEqualTo(90);
        assertThat(first.path("status").asText()).isEqualTo("COMPLETE");
        assertThat(first.at("/tasks/total").asInt()).isEqualTo(100);
        assertThat(first.at("/tasks/active").asInt()).isEqualTo(99);
        assertThat(first.at("/tasks/completed").asInt()).isEqualTo(1);
        assertThat(first.at("/tasks/atLimit").asBoolean()).isTrue();
        assertThat(first.at("/calendar/eventCount").asInt()).isEqualTo(100);
        assertThat(first.at("/calendar/atLimit").asBoolean()).isTrue();
        assertThat(first.at("/finance/budgetCount").asInt()).isEqualTo(2);
        assertThat(first.at("/finance/transactionCount").asInt()).isEqualTo(100);
        assertThat(first.at("/finance/transactionStatus").asText()).isEqualTo("AVAILABLE");
        assertThat(first.at("/finance/budgetsAtLimit").asBoolean()).isFalse();
        assertThat(first.at("/finance/transactionsAtLimit").asBoolean()).isTrue();
        assertAvailability(first);
        assertThat(first.path("sources")).allSatisfy(source -> assertThat(source.path("observedAt").isNull()).isTrue());
        assertRestReads(TOKEN);

        SOURCES.calls.clear();
        var secondReply = postDashboard(V1.replace("999", "0"), OTHER_TOKEN);
        assertThat(secondReply.getResponse().getStatus()).isEqualTo(200);
        var second = dashboard(secondReply);
        assertThat(second.path("periodDays").asInt()).isEqualTo(1);
        assertThat(second.path("status").asText()).isEqualTo("COMPLETE");
        assertThat(second.at("/tasks/total").asInt()).isEqualTo(2);
        assertThat(second.at("/tasks/active").asInt()).isEqualTo(2);
        assertThat(second.at("/tasks/completed").asInt()).isZero();
        assertThat(second.at("/calendar/eventCount").asInt()).isEqualTo(4);
        assertThat(second.at("/finance/budgetCount").asInt()).isEqualTo(5);
        assertThat(second.at("/finance/transactionCount").asInt()).isEqualTo(6);
        assertRestReads(OTHER_TOKEN);
        verify(rateLimiter, times(2)).check(any(), any(), isNull());
        verify(rateLimiter, times(2)).check(any(), any(), notNull());
    }

    @Test
    void validationAuthenticatesAndRejectsBeforeSourceCalls(CapturedOutput output) throws Exception {
        assertThat(postDashboard(V1, null).getResponse().getStatus()).isEqualTo(401);
        var invalidOperation = "{\"operationId\":\"unknown\"}";
        var malformedBody = "{\"query\":";
        assertRequestError(postDashboard(invalidOperation, TOKEN), 400, "INVALID_OPERATION");
        assertRequestError(postDashboard(malformedBody, TOKEN), 400, "INVALID_REQUEST");
        assertGraphQlMediaError(invalidOperation, "INVALID_OPERATION");
        assertGraphQlMediaError(malformedBody, "INVALID_REQUEST");
        assertRequestError(postDashboard(V1.replace("999", "\"untrusted\""), TOKEN), 200, "INVALID_INPUT");
        assertRequestError(postDashboard(V1.replace("999", "\"untrusted\""), TOKEN,
                MediaTypes.APPLICATION_GRAPHQL_RESPONSE), 400, "INVALID_INPUT");
        var unknownOperation = Map.of("query", "query Known { dashboard { status } }", "operationName", "unknown");
        assertRequestError(postDashboard(json.writeValueAsString(unknownOperation), TOKEN), 200, "INVALID_OPERATION");

        var multilineError = assertRequestError(raw("""
                {
                  dashboard {
                    %s
                  }
                }
                """.formatted(SOURCE_DETAIL.replace('-', '_'))), 200, "SCHEMA_VALIDATION_FAILED");
        assertThat(multilineError.at("/locations/0/line").asInt()).isEqualTo(3);
        assertThat(multilineError.at("/locations/0/column").asInt()).isEqualTo(5);
        var invalidSelections = List.of(
                "{ dashboard(accountId: \"untrusted\") { status } }",
                "{ dashboard(periodDays: 10) { status } dashboard(periodDays: 20) { status } }");
        for (String invalid : invalidSelections) {
            var error = assertRequestError(raw(invalid), 200, "SCHEMA_VALIDATION_FAILED");
            assertThat(error.at("/locations/0/line").asInt()).isEqualTo(1);
            assertThat(error.at("/locations/0/column").asInt()).isPositive();
        }
        String expensive = IntStream.range(0, 101).mapToObj(index -> "n" + index + ":status")
                .collect(Collectors.joining(" ", "{ dashboard { ", " } }"));
        var overLimit = List.of(
                "{ left: dashboard { status } right: dashboard { status } }",
                "query { ...First ...Second } fragment First on Query { dashboard {status} } "
                        + "fragment Second on Query { other: dashboard {status} }",
                "query { dashboard { ...F ...F } } fragment F on Dashboard { "
                        + IntStream.range(0, 50).mapToObj(index -> "a" + index + ":status").collect(Collectors.joining(" "))
                        + " }",
                "query { dashboard { ...Cycle } } fragment Cycle on Dashboard { ...Cycle }",
                "{ __schema { types { fields { type { ofType { ofType { ofType { ofType { name } } } } } } } } }",
                expensive);
        for (String invalid : overLimit) {
            var error = assertRequestError(raw(invalid), 200, "QUERY_LIMIT_EXCEEDED");
            assertThat(error.at("/locations/0/line").asInt()).isPositive();
            assertThat(error.at("/locations/0/column").asInt()).isPositive();
        }
        assertThat(SOURCES.calls).isEmpty();
        assertThat(output.getAll()).doesNotContain(TOKEN, SOURCE_DETAIL.replace('-', '_'));

        var merged = raw("""
                query { ...Tasks ...Calendar }
                fragment Tasks on Query { view: dashboard { tasks { total } } }
                fragment Calendar on Query { view: dashboard { calendar { eventCount } } }
                """);
        var result = json.readTree(merged.getResponse().getContentAsByteArray()).at("/data/view");
        assertThat(result.at("/tasks/total").asInt()).isEqualTo(100);
        assertThat(result.at("/calendar/eventCount").asInt()).isEqualTo(100);
        assertRestReads(TOKEN);
    }

    private void assertGraphQlMediaError(String body, String code) throws Exception {
        var response = postDashboard(body, TOKEN, MediaTypes.APPLICATION_GRAPHQL_RESPONSE);
        assertThat(response.getResponse().getContentType()).isNotNull();
        assertThat(MediaTypes.APPLICATION_GRAPHQL_RESPONSE.isCompatibleWith(
                MediaType.parseMediaType(response.getResponse().getContentType()))).isTrue();
        assertRequestError(response, 400, code);
    }

    private JsonNode assertRequestError(MvcResult reply, int status, String code) throws IOException {
        assertThat(reply.getResponse().getStatus()).isEqualTo(status);
        var body = reply.getResponse().getContentAsString();
        assertThat(body).doesNotContain("accountId", "untrusted", SOURCE_DETAIL.replace('-', '_'));
        var result = json.readTree(body);
        assertThat(result.has("data")).isFalse();
        assertThat(result.at("/errors/0/extensions/code").asText()).isEqualTo(code);
        assertThat(result.at("/errors/0/extensions/classification").asText()).isEqualTo("ValidationError");
        return result.at("/errors/0");
    }

    private static void assertRestReads(String token) {
        assertThat(SOURCES.calls).extracting(request -> request.uri().toString()).containsExactlyInAnyOrder(
                TASK_ORIGIN + TASKS,
                CALENDAR_ORIGIN + EVENTS,
                FINANCE_ORIGIN + BUDGETS,
                FINANCE_ORIGIN + TRANSACTIONS);
        assertThat(SOURCES.calls).allSatisfy(request -> {
            assertThat(request.headers().firstValue("Authorization")).contains(token);
            assertThat(request.headers().firstValue("X-Correlation-ID")).contains(CORRELATION);
        });
    }

    static JsonNode source(JsonNode dashboard, String identifier) {
        for (var source : dashboard.path("sources")) {
            if (source.path("source").asText().equals(identifier)) {
                return source;
            }
        }
        throw new AssertionError("Missing dashboard source " + identifier);
    }

    static void assertAvailability(JsonNode dashboard, String... unavailable) {
        assertThat(dashboard.path("sources")).hasSize(3);
        for (String id : List.of("tasks", "calendar", "finance")) {
            assertThat(source(dashboard, id).path("status").asText())
                    .isEqualTo(List.of(unavailable).contains(id) ? "UNAVAILABLE" : "AVAILABLE");
        }
    }

    @Test
    void capsStreamedRequestsAndSerializedResponses() throws Exception {
        String overLimit = "{\"query\":\"{ dashboard {status} }\"}" + " ".repeat(65_536);
        String chunked = Integer.toHexString(overLimit.length()) + "\r\n" + overLimit + "\r\n0\r\n\r\n";
        assertThat(socket.exchange("POST /graphql", "Transfer-Encoding: chunked\r\n", chunked).status())
                .contains(" 413 ");
        assertThat(socket.exchange("POST /graphql", "Accept: text/event-stream\r\nTransfer-Encoding: chunked\r\n",
                chunked).status()).contains(" 406 ");
        assertThat(SOURCES.calls).isEmpty();

        var response = raw("{ dashboard { sources { " + "a".repeat(23_000) + ":source } } }").getResponse();
        assertThat(response.getContentAsByteArray()).hasSizeLessThan(65_536);
        assertThat(json.readTree(response.getContentAsByteArray()).path("errors").get(0).path("message").asText())
                .contains("within its limit");
    }

    @Test
    void slowFinanceBodyTimesOutAndLeavesOtherSourcesAvailable(CapturedOutput output) throws Exception {
        var blocked = new CompletableFuture<HttpResponse<byte[]>>();
        SOURCES.behaviors.put(TRANSACTIONS, blocked);
        var result = dashboard(postDashboard(V1, TOKEN));
        assertThat(result.path("status").asText()).isEqualTo("PARTIAL");
        assertThat(result.path("tasks").path("total").asInt()).isEqualTo(100);
        assertFinancePartial(result);
        assertRestDeadline(BUDGETS, Duration.ofMillis(500));
        assertRestDeadline(TRANSACTIONS, Duration.ofMillis(500));
        assertThat(blocked.isCancelled()).isTrue();
        assertThat(meters.find("gateway.dashboard.source").tags("source", "finance_transactions", "outcome", "timeout")
                .timer().count()).isPositive();
        assertThat(output.getAll()).doesNotContain(TOKEN, SOURCE_DETAIL, FINANCE_ORIGIN.getHost());
    }

    @Test
    @DirtiesContext(methodMode = DirtiesContext.MethodMode.AFTER_METHOD)
    void openTransactionCircuitPreservesBudgetsEvenWhenEveryOtherReadFails() throws Exception {
        assertThat(dashboard(postDashboard(V1, TOKEN)).path("status").asText()).isEqualTo("COMPLETE");
        SOURCES.calls.clear();
        SOURCES.behaviors.put(TRANSACTIONS, new RestReply(504, RestFixture.financeCount(4)));
        for (int request = 0; request < 6; request++) {
            var result = dashboard(postDashboard(V1, TOKEN));
            assertThat(result.path("status").asText()).isEqualTo("PARTIAL");
            assertFinancePartial(result);
        }
        assertThat(SOURCES.calls).filteredOn(request -> request.uri().getPath().equals(BUDGETS)).hasSize(6);
        assertThat(SOURCES.calls).filteredOn(request -> request.uri().getPath().equals(TRANSACTIONS)).hasSize(5);

        SOURCES.behaviors.put(TASKS, new RestReply(503, ""));
        SOURCES.behaviors.put(EVENTS, new RestReply(503, ""));
        var onlyBudgets = dashboard(postDashboard(V1, TOKEN));
        assertThat(onlyBudgets.path("status").asText()).isEqualTo("PARTIAL");
        assertThat(onlyBudgets.at("/finance/budgetCount").asInt()).isEqualTo(2);
        assertThat(onlyBudgets.at("/finance/transactionStatus").asText()).isEqualTo("UNAVAILABLE");
        assertThat(source(onlyBudgets, "finance").path("status").asText()).isEqualTo("PARTIAL");
        assertThat(source(onlyBudgets, "tasks").path("status").asText()).isEqualTo("UNAVAILABLE");
        assertThat(source(onlyBudgets, "calendar").path("status").asText()).isEqualTo("UNAVAILABLE");
    }

    private static void assertFinancePartial(JsonNode result) {
        assertThat(result.at("/finance/budgetCount").asInt()).isEqualTo(2);
        assertThat(result.at("/finance/transactionCount").asInt()).isZero();
        assertThat(result.at("/finance/transactionStatus").asText()).isEqualTo("UNAVAILABLE");
        assertThat(result.at("/finance/status").asText()).isEqualTo("PARTIAL");
        assertThat(source(result, "finance").path("status").asText()).isEqualTo("PARTIAL");
        for (String healthy : List.of("tasks", "calendar")) {
            assertThat(source(result, healthy).path("status").asText()).isEqualTo("AVAILABLE");
        }
    }

    @Test
    void shorterSourceDeadlineBoundsTheOutgoingReadAndCancelsIt() throws Exception {
        var sourceTimeout = Duration.ofMillis(200);
        var bounded = aggregator(sourceTimeout, Duration.ofSeconds(2));
        var blocked = new CompletableFuture<HttpResponse<byte[]>>();
        SOURCES.behaviors.put(BUDGETS, blocked);
        var result = bounded.aggregate(30, TOKEN, SUBJECT, CORRELATION);
        assertThat(result.status()).isEqualTo(DashboardSnapshot.AggregateStatus.PARTIAL);
        assertAvailability(json.valueToTree(result), "finance");
        assertRestDeadline(BUDGETS, sourceTimeout);
        assertThat(blocked.isCancelled()).isTrue();
        assertThat(SOURCES.calls).noneMatch(request -> request.uri().getPath().equals(TRANSACTIONS));
    }

    private static void assertRestDeadline(String path, Duration maximum) {
        assertThat(SOURCES.calls).filteredOn(request -> request.uri().getPath().equals(path))
                .singleElement().satisfies(request ->
                        assertThat(request.timeout().orElseThrow()).isPositive().isLessThanOrEqualTo(maximum));
    }

    @Test
    void invalidAndOversizedRestPayloadsProduceUnavailableSources(CapturedOutput output) throws Exception {
        String rejectedBody = "{\"total\":1,\"active\":1,\"completed\":0,\"atLimit\":false,\"detail\":\"" + SOURCE_DETAIL + "\"}";
        SOURCES.behaviors.put(TASKS, new RestReply(503, rejectedBody));
        var partial = dashboard(postDashboard(V1, TOKEN));
        assertThat(partial.path("status").asText()).isEqualTo("PARTIAL");
        assertAvailability(partial, "tasks");
        assertRestReads(TOKEN);

        SOURCES.behaviors.put(TASKS, new RestReply(200, SOURCE_DETAIL));
        SOURCES.behaviors.put(EVENTS, new RestReply(200, "{\"eventCount\":100,\"atLimit\":true}" + " ".repeat(512 * 1024)));
        SOURCES.behaviors.put(BUDGETS, new RestReply(200, "{\"items\":[42]}"));
        var response = postDashboard(V1, TOKEN);
        assertThat(dashboard(response).path("status").asText()).isEqualTo("UNAVAILABLE");
        assertAvailability(dashboard(response), "tasks", "calendar", "finance");
        assertThat(response.getResponse().getContentAsString()).doesNotContain(SOURCE_DETAIL, TOKEN, TASK_ORIGIN.getHost());
        assertThat(output.getAll()).doesNotContain(SOURCE_DETAIL, TOKEN, TASK_ORIGIN.getHost());
    }

    @Test
    void bulkheadRejectsOnlySaturatedSourceAndOwnerCancellationReleasesIt() throws Exception {
        var blocked = new CompletableFuture<HttpResponse<byte[]>>();
        var entered = new CountDownLatch(1);
        SOURCES.behaviors.put(TASKS, blocked);
        SOURCES.entered = entered;
        long calendarCalls = successfulCalls("calendar");
        long financeCalls = successfulCalls("finance_transactions");
        var ownerBudget = Duration.ofSeconds(5);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var owner = executor.submit(() -> aggregator(ownerBudget, ownerBudget)
                    .aggregate(30, TOKEN, SUBJECT, CORRELATION));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            await().atMost(Duration.ofSeconds(2)).until(() ->
                    successfulCalls("calendar") > calendarCalls && successfulCalls("finance_transactions") > financeCalls);
            var concurrent = dashboard(postDashboard(V1, TOKEN));
            assertThat(concurrent.path("status").asText()).isEqualTo("PARTIAL");
            assertAvailability(concurrent, "tasks");
            assertThat(meters.find("gateway.dashboard.source").tags("source", "tasks", "outcome", "bulkhead_rejected")
                    .timer().count()).isPositive();
            owner.cancel(true);
        } finally {
            SOURCES.entered = null;
        }
        assertThat(blocked.isCancelled()).isTrue();
        SOURCES.behaviors.remove(TASKS);
        assertThat(dashboard(postDashboard(V1, TOKEN)).path("status").asText()).isEqualTo("COMPLETE");
    }

    private DashboardAggregationService aggregator(Duration sourceTimeout, Duration overallTimeout) {
        return new DashboardAggregationService(
                dashboardRestClient, grpc, resilience, observations, sourceTimeout, overallTimeout);
    }

    private long successfulCalls(String source) {
        var timer = meters.find("gateway.dashboard.source").tags("source", source, "outcome", "available").timer();
        return timer == null ? 0 : timer.count();
    }

    @Test
    void keepsRateLimitAndHealthSemantics() throws Exception {
        doThrow(new GatewayRateLimitExceededException(10, 3)).when(rateLimiter).check(any(), any(), isNull());
        var limited = postDashboard(V1, TOKEN).getResponse();
        assertThat(limited.getStatus()).isEqualTo(429);
        assertThat(limited.getHeader(HttpHeaders.RETRY_AFTER)).isEqualTo("3");
        assertThat(socket.exchange("GET /actuator/health/readiness", "", "").status()).contains(" 200 ");
        assertThat(SOURCES.calls).isEmpty();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "LIFEOS_DASHBOARD_BENCHMARK", matches = "1")
    void localSocketBenchmark() throws Exception {
        measure("warmup", 20, "COMPLETE");
        measure("complete", 120, "COMPLETE");
        SOURCES.behaviors.put(TRANSACTIONS, (Supplier<?>) CompletableFuture::new);
        assertThat(measure("timeout", 24, "PARTIAL")).isBetween(400.0, 900.0);
    }

    private double measure(String label, int requests, String expectedStatus) throws Exception {
        try (var workers = Executors.newFixedThreadPool(4, Thread.ofVirtual().factory())) {
            List<Callable<Measurement>> jobs = new ArrayList<>();
            for (int index = 0; index < requests; index++) {
                jobs.add(() -> {
                    long start = System.nanoTime();
                    var reply = socket.exchange("POST /graphql", "Content-Length: " + V1.length() + "\r\n", V1);
                    long nanos = System.nanoTime() - start;
                    assertThat(reply.status()).contains(" 200 ");
                    var result = json.readTree(reply.body()).at("/data/dashboard");
                    assertThat(result.path("status").asText()).isEqualTo(expectedStatus);
                    if (expectedStatus.equals("PARTIAL")) {
                        assertFinancePartial(result);
                    }
                    return new Measurement(nanos, reply.body().getBytes(StandardCharsets.UTF_8).length);
                });
            }
            var samples = new ArrayList<Measurement>();
            for (var result : workers.invokeAll(jobs, 20, TimeUnit.SECONDS)) {
                samples.add(result.get());
            }
            var times = samples.stream().map(Measurement::nanos).sorted().toList();
            var sizes = samples.stream().map(Measurement::size).sorted().toList();
            System.out.printf("%s n=%d p50=%.2fms p95=%.2fms p99=%.2fms payload=%d–%d bytes%n",
                    label, requests, percentile(times, 0.50), percentile(times, 0.95), percentile(times, 0.99),
                    sizes.getFirst(), sizes.getLast());
            return percentile(times, 0.50);
        }
    }

    private static double percentile(List<Long> sorted, double rank) {
        return sorted.get((int) Math.ceil(sorted.size() * rank) - 1) / 1_000_000.0;
    }

    static class SameSocketManagement implements ApplicationContextInitializer<ConfigurableApplicationContext> {

        @Override
        public void initialize(ConfigurableApplicationContext application) {
            var sources = application.getEnvironment().getPropertySources();
            for (var source : sources) {
                if (source instanceof MapPropertySource properties
                        && properties.containsProperty("management.server.address")) {
                    var values = new HashMap<String, Object>();
                    for (String name : properties.getPropertyNames()) {
                        if (!name.equals("management.server.address")) {
                            values.put(name, properties.getProperty(name));
                        }
                    }
                    sources.replace(source.getName(), new MapPropertySource(source.getName(), values));
                }
            }
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class LocalSocketConfiguration {

        @Bean
        SocketDirectory socketDirectory() throws IOException {
            return new SocketDirectory(Files.createTempDirectory("dash-"));
        }

        @Bean
        WebServerFactoryCustomizer<TomcatServletWebServerFactory> localDashboardSocket(SocketDirectory socket) {
            return factory -> factory.addConnectorCustomizers(connector -> {
                if (!connector.setProperty("unixDomainSocketPath", socket.path().toString())) {
                    throw new IllegalStateException("Tomcat did not accept the test socket path");
                }
            });
        }
    }

    record SocketDirectory(Path directory) implements AutoCloseable {

        Path path() {
            return directory.resolve("http.sock");
        }

        SocketReply exchange(String requestLine, String headers, String body) throws Exception {
            try (var channel = SocketChannel.open(StandardProtocolFamily.UNIX);
                    var worker = Executors.newVirtualThreadPerTaskExecutor()) {
                var result = worker.submit(() -> {
                    channel.connect(UnixDomainSocketAddress.of(path()));
                    var output = Channels.newOutputStream(channel);
                    output.write((requestLine + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n"
                            + "Content-Type: application/json\r\nAuthorization: " + TOKEN + "\r\n"
                            + headers + "\r\n" + body).getBytes(StandardCharsets.UTF_8));
                    String response = new String(Channels.newInputStream(channel).readNBytes(72 * 1024),
                            StandardCharsets.UTF_8);
                    return new SocketReply(response.substring(0, response.indexOf("\r\n")),
                            response.substring(response.indexOf("\r\n\r\n") + 4));
                });
                try {
                    return result.get(5, TimeUnit.SECONDS);
                } finally {
                    result.cancel(true);
                }
            }
        }

        @Override
        public void close() throws IOException {
            Files.deleteIfExists(path());
            Files.deleteIfExists(directory);
        }
    }

    private record SocketReply(String status, String body) {}

    private record Measurement(long nanos, int size) {}

    private MvcResult raw(String query) throws Exception {
        return postDashboard(json.writeValueAsString(Map.of("query", query)), TOKEN);
    }

    private MvcResult postDashboard(String body, String token) throws Exception {
        return postDashboard(body, token, MediaType.APPLICATION_JSON);
    }

    private MvcResult postDashboard(String body, String token, MediaType accept) throws Exception {
        var request = post("/graphql").contentType(MediaType.APPLICATION_JSON).accept(accept)
                .header("X-Correlation-ID", CORRELATION).content(body);
        if (token != null) {
            request.header(HttpHeaders.AUTHORIZATION, token);
        }
        return perform(mvc.perform(request).andReturn());
    }

    private MvcResult perform(MvcResult initial) throws Exception {
        return initial.getRequest().isAsyncStarted() ? mvc.perform(asyncDispatch(initial)).andReturn() : initial;
    }

    private JsonNode dashboard(MvcResult reply) throws Exception {
        return json.readTree(reply.getResponse().getContentAsByteArray()).path("data").path("dashboard");
    }

    static GatewayAuthenticatedSubject subject(String account) {
        return new GatewayAuthenticatedSubject(UUID.fromString(account), UUID.randomUUID(), "PASSWORD",
                (account.equals(OTHER_ACCOUNT) ? "b" : "a").repeat(64));
    }

    private record RestReply(int status, String body) {}

    private static final class RestFixture {

        final ConcurrentLinkedQueue<HttpRequest> calls = new ConcurrentLinkedQueue<>();
        final Map<String, Object> behaviors = new ConcurrentHashMap<>();
        volatile CountDownLatch entered;

        @SuppressWarnings("unchecked")
        HttpClient client() {
            HttpClient client = mock(HttpClient.class);
            when(client.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenAnswer(invocation -> {
                HttpRequest request = invocation.getArgument(0);
                HttpResponse.BodyHandler<byte[]> handler = invocation.getArgument(1);
                calls.add(request);
                String path = request.uri().getPath();
                Object behavior = behaviors.get(path);
                if (behavior instanceof Supplier<?> supplier) {
                    return supplier.get();
                }
                if (behavior instanceof CompletableFuture<?> blocked) {
                    if (entered != null && path.equals(TASKS)) {
                        entered.countDown();
                    }
                    return blocked;
                }
                var reply = behavior instanceof RestReply override ? override : defaultReply(request);
                HttpResponse.ResponseInfo info = mock(HttpResponse.ResponseInfo.class);
                when(info.statusCode()).thenReturn(reply.status());
                var subscriber = handler.apply(info);
                var cancelled = new AtomicBoolean();
                subscriber.onSubscribe(new Flow.Subscription() {
                    @Override
                    public void request(long count) {}

                    @Override
                    public void cancel() {
                        cancelled.set(true);
                    }
                });
                byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
                for (int offset = 0; offset < bytes.length && !cancelled.get(); offset += 4096) {
                    subscriber.onNext(List.of(ByteBuffer.wrap(bytes, offset, Math.min(4096, bytes.length - offset))));
                }
                if (!cancelled.get()) {
                    subscriber.onComplete();
                }
                return subscriber.getBody().toCompletableFuture().thenApply(body -> {
                    HttpResponse<byte[]> response = mock(HttpResponse.class);
                    when(response.statusCode()).thenReturn(reply.status());
                    when(response.body()).thenReturn(body);
                    return response;
                });
            });
            return client;
        }

        private static RestReply defaultReply(HttpRequest request) {
            boolean other = request.headers().firstValue("Authorization").filter(OTHER_TOKEN::equals).isPresent();
            String body = switch (request.uri().getPath()) {
                case TASKS -> other ? "{\"total\":2,\"active\":2,\"completed\":0,\"atLimit\":false}"
                        : "{\"total\":100,\"active\":99,\"completed\":1,\"atLimit\":true}";
                case EVENTS -> other ? "{\"eventCount\":4,\"atLimit\":false}"
                        : "{\"eventCount\":100,\"atLimit\":true}";
                case BUDGETS -> financeCount(other ? 5 : 2);
                case TRANSACTIONS -> financeCount(other ? 6 : 100);
                default -> throw new AssertionError("Unexpected dashboard source");
            };
            return new RestReply(200, body);
        }

        private static String financeCount(int count) {
            return "{\"count\":" + count + ",\"atLimit\":" + (count == 100) + "}";
        }
    }
}
