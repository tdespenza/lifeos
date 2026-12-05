package com.lifeos.gateway.graphql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.notNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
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
import io.micrometer.core.instrument.MeterRegistry;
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
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT, properties = {
    "gateway.authentication.workload-token=test-only-gateway-workload-token",
    "gateway.rate-limit.key-secret=test-only-rate-limit-secret",
    "gateway.dashboard.source-timeout=1200ms",
    "gateway.dashboard.aggregate-timeout=500ms",
    "gateway.upstream.bulkhead.max-concurrent-requests=${LIFEOS_GATEWAY_UPSTREAM_MAX_CONCURRENT_REQUESTS:1}",
    "management.server.port=8080",
    "server.port=8080",
    "management.health.redis.enabled=false",
    "management.opentelemetry.tracing.export.otlp.enabled=false"
})
@AutoConfigureMockMvc
@ContextConfiguration(initializers = DashboardGraphQlContractTest.SameSocketManagement.class)
@Import(DashboardGraphQlContractTest.LocalSocketConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
class DashboardGraphQlContractTest {

    static final String TOKEN = "Bearer dashboard-token-synthetic";
    static final String CORRELATION = "00000000-0000-4000-8000-000000000123";
    static final String V1 = """
            {"operationId":"DashboardV1","variables":{"periodDays":999}}""";
    static final GatewayAuthenticatedSubject SUBJECT = subject("00000000-0000-4000-8000-000000000001");
    private static final String TASKS = "/api/v1/tasks";
    private static final String EVENTS = "/api/v1/calendar/events";
    private static final String BUDGETS = "/api/v1/finance/budgets";
    private static final String TRANSACTIONS = "/api/v1/finance/transactions";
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
    private DashboardAggregationService aggregation;

    @TestBean
    private DashboardRestClient dashboardRestClient;

    @MockitoBean
    private GatewayAuthenticationClient authenticationClient;

    @MockitoBean
    private GatewayRateLimiter rateLimiter;

    static DashboardRestClient dashboardRestClient() {
        URI upstream = URI.create("http://dashboard-private.invalid");
        return new DashboardRestClient(SOURCES.client(), new ObjectMapper(), upstream, upstream, upstream);
    }

    @BeforeEach
    void authenticate() {
        when(authenticationClient.authenticate(TOKEN)).thenReturn(SUBJECT);
        when(authenticationClient.authenticate(null)).thenThrow(new GatewayAuthenticationFailureException());
    }

    @AfterEach
    void clearFixture() {
        SOURCES.calls.clear();
        SOURCES.behaviors.clear();
    }

    @Test
    void persistedPostPreservesScopeAndReturnsAllSources() throws Exception {
        var reply = postDashboard(V1, TOKEN);
        assertThat(reply.getResponse().getStatus()).isEqualTo(200);
        assertThat(reply.getResponse().getHeader("X-Correlation-ID")).isEqualTo(CORRELATION);
        var result = dashboard(reply);
        assertThat(result.path("periodDays").asInt()).isEqualTo(90);
        assertThat(result.path("status").asText()).isEqualTo("COMPLETE");
        assertThat(result.path("tasks").path("completed").asInt()).isEqualTo(1);
        assertThat(result.path("calendar").path("eventCount").asInt()).isEqualTo(1);
        assertThat(result.path("finance").path("budgetCount").asInt()).isEqualTo(1);
        assertThat(result.path("finance").path("transactionCount").asInt()).isEqualTo(1);
        assertThat(result.path("sources")).hasSize(3);
        for (var source : result.path("sources")) {
            assertThat(source.path("status").asText()).isEqualTo("AVAILABLE");
            assertThat(source.get("observedAt").isNull()).isTrue();
        }
        assertThat(SOURCES.calls).extracting(request -> request.uri().getPath())
                .containsExactlyInAnyOrder(TASKS, EVENTS, BUDGETS, TRANSACTIONS);
        assertThat(SOURCES.calls).allSatisfy(request -> {
            assertThat(request.headers().firstValue("Authorization")).contains(TOKEN);
            assertThat(request.headers().firstValue("X-Correlation-ID")).contains(CORRELATION);
        });
        verify(rateLimiter).check(any(), any(), isNull());
        verify(rateLimiter).check(any(), any(), notNull());
    }

    @Test
    void validationAuthenticatesAndRejectsBeforeSourceCalls(CapturedOutput output) throws Exception {
        assertThat(postDashboard(V1, null).getResponse().getStatus()).isEqualTo(401);
        assertThat(postDashboard("{\"operationId\":\"unknown\"}", TOKEN).getResponse().getStatus()).isEqualTo(400);
        assertThat(postDashboard("{\"query\":", TOKEN).getResponse().getStatus()).isEqualTo(400);

        String expensive = IntStream.range(0, 101).mapToObj(index -> "n" + index + ":status")
                .collect(Collectors.joining(" ", "{ dashboard { ", " } }"));
        var invalidQueries = List.of(
                "{ dashboard { " + SOURCE_DETAIL.replace('-', '_') + " } }",
                "{ dashboard(accountId: \"untrusted\") { status } }",
                "{ left: dashboard { status } right: dashboard { status } }",
                "query { ...First ...Second } fragment First on Query { dashboard {status} } "
                        + "fragment Second on Query { other: dashboard {status} }",
                "query { dashboard { ...F ...F } } fragment F on Dashboard { "
                        + IntStream.range(0, 50).mapToObj(index -> "a" + index + ":status").collect(Collectors.joining(" "))
                        + " }",
                "query { dashboard { ...Cycle } } fragment Cycle on Dashboard { ...Cycle }",
                "{ __schema { types { fields { type { ofType { ofType { ofType { ofType { name } } } } } } } } }",
                expensive);
        for (String invalid : invalidQueries) {
            assertThat(raw(invalid).getResponse().getContentAsString())
                    .contains("Invalid GraphQL request").doesNotContain(invalid, "accountId", "untrusted");
        }
        assertThat(SOURCES.calls).isEmpty();
        assertThat(output.getAll()).doesNotContain(TOKEN, SOURCE_DETAIL.replace('-', '_'));
        var aliased = raw("query { ...View } fragment View on Query { dash: dashboard { status } }");
        assertThat(json.readTree(aliased.getResponse().getContentAsByteArray()).at("/data/dash/status").asText())
                .isEqualTo("COMPLETE");
        assertThat(SOURCES.calls).hasSize(4);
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
        assertThat(result.path("tasks").path("total").asInt()).isEqualTo(1);
        assertThat(result.path("finance").path("budgetCount").asInt()).isZero();
        assertThat(result.path("sources").get(2).path("status").asText()).isEqualTo("UNAVAILABLE");
        assertThat(blocked.isCancelled()).isTrue();
        assertThat(meters.find("gateway.dashboard.source").tags("source", "finance", "outcome", "timeout")
                .timer().count()).isPositive();
        assertThat(output.getAll()).doesNotContain(TOKEN, SOURCE_DETAIL, "dashboard-private.invalid");
    }

    @Test
    void invalidAndOversizedRestPayloadsProduceUnavailableSources(CapturedOutput output) throws Exception {
        SOURCES.behaviors.put(TASKS, SOURCE_DETAIL);
        var partial = dashboard(postDashboard(V1, TOKEN));
        assertThat(partial.path("status").asText()).isEqualTo("PARTIAL");
        assertThat(partial.at("/sources/0/status").asText()).isEqualTo("UNAVAILABLE");
        assertThat(partial.at("/sources/1/status").asText()).isEqualTo("AVAILABLE");

        SOURCES.behaviors.put(EVENTS, "[" + " ".repeat(512 * 1024) + "]");
        SOURCES.behaviors.put(BUDGETS, "{\"content\":[42]}");
        var response = postDashboard(V1, TOKEN);
        assertThat(dashboard(response).path("status").asText()).isEqualTo("UNAVAILABLE");
        assertThat(response.getResponse().getContentAsString()).doesNotContain(SOURCE_DETAIL, TOKEN, "dashboard-private.invalid");
        assertThat(output.getAll()).doesNotContain(SOURCE_DETAIL, TOKEN, "dashboard-private.invalid");
    }

    @Test
    void bulkheadRejectsOnlySaturatedSourceAndOwnerCancellationReleasesIt() throws Exception {
        var blocked = new CompletableFuture<HttpResponse<byte[]>>();
        var entered = new CountDownLatch(1);
        SOURCES.behaviors.put(TASKS, blocked);
        SOURCES.entered = entered;
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var owner = executor.submit(() -> aggregation.aggregate(30, TOKEN, SUBJECT, CORRELATION));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            var concurrent = dashboard(postDashboard(V1, TOKEN));
            assertThat(concurrent.path("status").asText()).isEqualTo("PARTIAL");
            assertThat(concurrent.path("sources").get(0).path("status").asText()).isEqualTo("UNAVAILABLE");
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
        measure("timeout", 24, "PARTIAL");
    }

    private void measure(String label, int requests, String expectedStatus) throws Exception {
        try (var workers = Executors.newFixedThreadPool(4, Thread.ofVirtual().factory())) {
            List<Callable<Measurement>> jobs = new ArrayList<>();
            for (int index = 0; index < requests; index++) {
                jobs.add(() -> {
                    long start = System.nanoTime();
                    var reply = socket.exchange("POST /graphql", "Content-Length: " + V1.length() + "\r\n", V1);
                    long nanos = System.nanoTime() - start;
                    assertThat(reply.status()).contains(" 200 ");
                    assertThat(json.readTree(reply.body()).at("/data/dashboard/status").asText()).isEqualTo(expectedStatus);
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
        var request = post("/graphql").contentType(MediaType.APPLICATION_JSON)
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
        return new GatewayAuthenticatedSubject(UUID.fromString(account), UUID.randomUUID(), "PASSWORD");
    }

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
                Object behavior = behaviors.getOrDefault(path,
                        path.equals(TASKS) ? "[{\"status\":\"COMPLETED\"}]" : "{\"content\":[{}]}");
                if (behavior instanceof Supplier<?> supplier) {
                    return supplier.get();
                }
                if (behavior instanceof CompletableFuture<?> blocked) {
                    if (entered != null && path.equals(TASKS)) {
                        entered.countDown();
                    }
                    return blocked;
                }
                HttpResponse.ResponseInfo info = mock(HttpResponse.ResponseInfo.class);
                when(info.statusCode()).thenReturn(200);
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
                byte[] bytes = ((String) behavior).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                for (int offset = 0; offset < bytes.length && !cancelled.get(); offset += 4096) {
                    subscriber.onNext(List.of(ByteBuffer.wrap(bytes, offset, Math.min(4096, bytes.length - offset))));
                }
                if (!cancelled.get()) {
                    subscriber.onComplete();
                }
                return subscriber.getBody().toCompletableFuture().thenApply(body -> {
                    HttpResponse<byte[]> response = mock(HttpResponse.class);
                    when(response.statusCode()).thenReturn(200);
                    when(response.body()).thenReturn(body);
                    return response;
                });
            });
            return client;
        }
    }
}
