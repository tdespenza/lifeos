package com.lifeos.desktop;

import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;

/** Bounded HTTPS transport for the existing identity and protected API contracts. */
final class IdentityHttpClient implements SessionCoordinator.Identity {
    private static final int MAX_BODY = 262144;
    private static final Duration TIMEOUT = Duration.ofSeconds(8);
    private final ApiOrigin origin;
    private final ObjectMapper json;
    private final Exchange exchange;

    IdentityHttpClient(ApiOrigin origin) {
        this(origin, networkExchange());
    }

    private static Exchange networkExchange() {
        var tls = new SSLParameters();
        tls.setEndpointIdentificationAlgorithm("HTTPS");
        HttpClient client = HttpClient.newBuilder().sslParameters(tls).connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        return request -> {
            var pending = client.sendAsync(request, response -> new BoundedBody());
            try {
                HttpResponse<byte[]> response = pending.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                return new Response(response.statusCode(), response.body());
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                pending.cancel(true);
                throw new IOException("Request interrupted");
            } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException exception) {
                pending.cancel(true);
                throw new IOException("LifeOS service unavailable", exception.getCause());
            }
        };
    }

    IdentityHttpClient(ApiOrigin origin, Exchange exchange) {
        this.origin = origin;
        this.exchange = exchange;
        this.json = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.json.getFactory().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION.mappedFeature());
        this.json.getFactory().setStreamReadConstraints(StreamReadConstraints.builder()
                .maxNestingDepth(32).maxStringLength(MAX_BODY).maxNumberLength(32).build());
    }

    @Override
    public SessionCoordinator.Tokens login(String email, String password, String displayName, boolean register)
            throws IOException {
        if (register) {
            try {
                requireSuccess(postJson("/api/v1/accounts", Map.of("email", email, "password", password, "displayName", displayName),
                        Map.of("Idempotency-Key", UUID.randomUUID().toString())).status);
            } catch (SessionCoordinator.Unchanged rejection) {
                throw rejection;
            } catch (IOException failure) {
                // Account creation does not replace a session. Only the subsequent login can do that.
                throw new SessionCoordinator.Unchanged(
                        "Account creation could not be confirmed. Check your details or try signing in.");
            }
        }
        var response = postJson("/api/v1/auth/login", Map.of("email", email, "password", password), Map.of());
        switch (response.status) {
            case 409 -> throw new SessionCoordinator.Unchanged(
                    "Your account cannot open another session. Sign out on a device you no longer use, then try again. "
                            + "If you cannot access that device, contact your LifeOS administrator.");
            case 400, 401, 429 -> throw new SessionCoordinator.Unchanged(
                    "LifeOS rejected that sign-in. Check your details or try again later.");
            default -> { }
        }
        return readTokens(response);
    }

    @Override
    public SessionCoordinator.Tokens refresh(String refreshToken, String idempotencyKey) throws IOException {
        return readTokens(postJson("/api/v1/auth/refresh", Map.of("refreshToken", refreshToken),
                Map.of("Idempotency-Key", idempotencyKey)));
    }

    @Override
    public SessionCoordinator.Result request(String path, String method, String body,
            Map<String, String> headers, String bearer) throws IOException {
        if (!"GET".equals(method) && !"POST".equals(method)) throw new IOException("Unsupported request");
        HttpRequest.Builder builder = requestBuilder(path).header("Authorization", "Bearer " + bearer);
        for (var entry : headers.entrySet()) {
            if (!entry.getKey().equalsIgnoreCase("Idempotency-Key") && !entry.getKey().equalsIgnoreCase("If-Match")) {
                throw new IOException("Unsupported request header");
            }
            builder.header(entry.getKey(), entry.getValue());
        }
        if ("POST".equals(method)) {
            byte[] bytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
            if (bytes.length > MAX_BODY) throw new IOException("Request too large");
            builder.header("Content-Type", "application/json").POST(singleSend(bytes));
        } else {
            builder.GET();
        }
        Response response = exchange.send(builder.build());
        if (response.body.length > MAX_BODY) throw new IOException("Response too large");
        return new SessionCoordinator.Result(response.status, new String(response.body, StandardCharsets.UTF_8));
    }

    @Override
    public void validateSession(String bearer) throws IOException {
        // Identity authenticates the bearer against durable session state before listing any devices.
        var result = request("/api/v1/auth/sessions?limit=1", "GET", null, Map.of(), bearer);
        if (result.status() == 401) throw new SessionCoordinator.Rejected();
        requireSuccess(result.status());
        try {
            JsonNode page = json.readTree(result.body());
            if (page == null || !page.path("sessions").isArray()) throw new IOException();
        } catch (IOException exception) {
            throw new IOException("Invalid session validation response.");
        }
    }

    @Override
    public void revoke(UUID sessionId, String bearer) throws IOException {
        SessionCoordinator.Result result = request("/api/v1/auth/sessions/" + sessionId + "/revoke",
                "POST", null, Map.of(), bearer);
        requireSuccess(result.status());
    }

    private Response postJson(String path, Map<String, String> body, Map<String, String> headers) throws IOException {
        byte[] bytes = json.writeValueAsBytes(body);
        if (bytes.length > MAX_BODY) throw new IOException("Request too large");
        // The JDK waits for 100 Continue before subscribing, including across TLS setup.
        HttpRequest.Builder builder = requestBuilder(path).header("Content-Type", "application/json").expectContinue(true);
        headers.forEach(builder::header);
        var payload = new OneShotBody(bytes);
        Response response;
        try {
            response = exchange.send(builder.POST(payload).build());
        } catch (IOException failure) {
            if (payload.disarm()) {
                if (failure.getCause() instanceof SSLException) {
                    throw new SessionCoordinator.Unchanged("Could not establish a secure connection. "
                            + "Check the gateway hostname and Java certificate trust, or contact your LifeOS administrator.");
                }
                throw notSent();
            }
            throw failure;
        }
        if (response.body.length > MAX_BODY) throw new IOException("Response too large");
        if (response.status == 429 && (payload.disarm() || hasProblemCode(response, "RATE_LIMIT_EXCEEDED"))) {
            throw new SessionCoordinator.Unchanged("LifeOS is limiting authentication requests. Wait and retry.");
        }
        if (response.status >= 500 && (payload.disarm()
                || (response.status == 503 && hasProblemCode(response, "RATE_LIMITER_UNAVAILABLE")))) {
            throw notSent();
        }
        return response;
    }

    // The gateway emits these problems before forwarding, even if its HTTP server sent 100 Continue.
    private boolean hasProblemCode(Response response, String code) {
        try {
            JsonNode problem = json.readTree(response.body);
            return problem != null && code.equals(problem.path("code").textValue());
        } catch (IOException failure) {
            return false;
        }
    }

    private static IOException notSent() {
        return new SessionCoordinator.Unchanged("LifeOS was unavailable before authentication. Try again later.");
    }

    private HttpRequest.Builder requestBuilder(String path) throws IOException {
        try {
            URI relative = URI.create(path);
            if (relative.isAbsolute() || relative.getRawAuthority() != null || relative.getRawFragment() != null
                    || relative.getRawPath() == null || !relative.getRawPath().startsWith("/api/")
                    || !relative.normalize().equals(relative)) {
                throw new IOException("Invalid API path");
            }
            return HttpRequest.newBuilder(origin.uri().resolve(relative)).timeout(TIMEOUT)
                    .header("Accept", "application/json").header("User-Agent", "LifeOS-Desktop/1");
        } catch (IllegalArgumentException exception) {
            throw new IOException("Invalid API request");
        }
    }

    private SessionCoordinator.Tokens readTokens(Response response) throws IOException {
        requireSuccess(response.status);
        try {
            JsonNode value = json.readTree(response.body);
            if (value == null || !value.isObject() || !"Bearer".equalsIgnoreCase(text(value, "tokenType"))) {
                throw new IOException("Invalid authentication response");
            }
            String access = text(value, "accessToken");
            String refresh = text(value, "refreshToken");
            String sessionText = text(value, "sessionId");
            UUID session = UUID.fromString(sessionText);
            JsonNode expires = value.get("expiresIn");
            JsonNode refreshExpires = value.get("refreshExpiresIn");
            if (!session.toString().equalsIgnoreCase(sessionText) || expires == null || !expires.isIntegralNumber()
                    || !expires.canConvertToLong() || refreshExpires == null || !refreshExpires.isIntegralNumber()
                    || !refreshExpires.canConvertToLong()) {
                throw new IOException("Invalid authentication response");
            }
            return new SessionCoordinator.Tokens(session, access, refresh, expires.longValue(), refreshExpires.longValue());
        } catch (RuntimeException | IOException exception) {
            throw new IOException("Invalid authentication response");
        }
    }

    private static String text(JsonNode value, String field) throws IOException {
        JsonNode node = value.get(field);
        if (node == null || !node.isTextual()) throw new IOException("Invalid authentication response");
        return node.textValue();
    }

    private static HttpRequest.BodyPublisher singleSend(byte[] bytes) {
        return bytes.length == 0 ? HttpRequest.BodyPublishers.noBody() : new OneShotBody(bytes);
    }

    private static final class OneShotBody implements HttpRequest.BodyPublisher {
        private final HttpRequest.BodyPublisher delegate;
        private final AtomicBoolean claimed = new AtomicBoolean();

        OneShotBody(byte[] bytes) {
            delegate = HttpRequest.BodyPublishers.ofByteArray(bytes);
        }

        /** True only if no transport subscribed. Winning also blocks any late subscription. */
        boolean disarm() {
            return claimed.compareAndSet(false, true);
        }

        @Override
        public long contentLength() {
            return delegate.contentLength();
        }

        @Override
        public void subscribe(Flow.Subscriber<? super ByteBuffer> subscriber) {
            if (claimed.compareAndSet(false, true)) {
                delegate.subscribe(subscriber);
            } else {
                subscriber.onSubscribe(new Flow.Subscription() {
                    @Override public void request(long n) { }
                    @Override public void cancel() { }
                });
                subscriber.onError(new IOException("Request cannot be replayed."));
            }
        }
    }

    private static void requireSuccess(int status) throws IOException {
        if (status < 200 || status >= 300) throw new IOException("LifeOS request was rejected or unavailable");
    }

    interface Exchange { Response send(HttpRequest request) throws IOException; }
    record Response(int status, byte[] body) {
        @Override public String toString() { return "Response[status=" + status + ", body=[redacted]]"; }
    }

    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private Flow.Subscription subscription;

        @Override public CompletionStage<byte[]> getBody() { return body; }
        @Override public void onSubscribe(Flow.Subscription value) { subscription = value; value.request(1); }
        @Override public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > MAX_BODY - bytes.size()) {
                    subscription.cancel();
                    body.completeExceptionally(new IOException("Response too large"));
                    return;
                }
                byte[] part = new byte[buffer.remaining()];
                buffer.get(part);
                bytes.writeBytes(part);
            }
            subscription.request(1);
        }
        @Override public void onError(Throwable throwable) { body.completeExceptionally(new IOException("Response unavailable")); }
        @Override public void onComplete() { body.complete(bytes.toByteArray()); }
    }
}
