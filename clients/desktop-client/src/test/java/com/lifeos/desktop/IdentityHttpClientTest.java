package com.lifeos.desktop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertThrowsExactly;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpRequest;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import org.junit.jupiter.api.Test;

class IdentityHttpClientTest {
    private static final UUID SESSION = UUID.fromString("de305d54-75b4-431b-adb2-eb6b9e546014");
    private final List<HttpRequest> requests = new ArrayList<>();
    private byte[] response = ("{\"sessionId\":\"" + SESSION + "\",\"accessToken\":\"access\","
            + "\"refreshToken\":\"refresh\",\"tokenType\":\"Bearer\",\"expiresIn\":300,"
            + "\"refreshExpiresIn\":86400}").getBytes(StandardCharsets.UTF_8);
    private int status = 200;
    private final IdentityHttpClient client = new IdentityHttpClient(ApiOrigin.parse("https://example.test"), request -> {
        requests.add(request);
        return new IdentityHttpClient.Response(status, response);
    });

    @Test
    void registrationPrecedesLoginAndJsonEscapesCredentials() throws Exception {
        var tokens = client.login("u\"@example.test", "p\nword", "Name", true);
        assertEquals(SESSION, tokens.sessionId);
        assertEquals(List.of("/api/v1/accounts", "/api/v1/auth/login"),
                requests.stream().map(request -> request.uri().getPath()).toList());
        assertTrue(requests.get(0).headers().firstValue("Idempotency-Key").isPresent());
        String body = body(requests.get(1));
        assertTrue(body.contains("u\\\"@example.test"));
        assertTrue(body.contains("p\\nword"));
        assertFalse(body.contains("p\nword"));
        assertTrue(requests.stream().allMatch(request -> "https".equals(request.uri().getScheme())));
    }

    @Test
    void refreshUsesIdempotencyAndRejectsBadResponses() throws Exception {
        client.refresh("refresh", "key-1");
        assertEquals("key-1", requests.get(0).headers().firstValue("Idempotency-Key").orElseThrow());
        byte[] valid = response;
        response = "{\"tokenType\":\"Bearer\",\"accessToken\":\"secret\"}".getBytes(StandardCharsets.UTF_8);
        String message = assertThrows(java.io.IOException.class, () -> client.refresh("refresh", "key-2")).getMessage();
        assertFalse(message.contains("secret"));
        response = valid;
        status = 302;
        assertThrows(java.io.IOException.class, () -> client.refresh("refresh", "key-3"));
    }

    @Test
    void onlyBearerRejectionEndsAnOtherwiseReadableSession() {
        status = 503;
        org.junit.jupiter.api.Assertions.assertThrowsExactly(java.io.IOException.class,
                () -> client.validateSession("token"));
        status = 401;
        assertThrows(SessionCoordinator.Rejected.class, () -> client.validateSession("token"));
    }

    @Test
    void aRefreshReportedAsUnsentCannotPublishItsBodyLater() {
        var pending = new java.util.concurrent.atomic.AtomicReference<HttpRequest>();
        var disconnected = new IdentityHttpClient(ApiOrigin.parse("https://example.test"), request -> {
            pending.set(request);
            throw new java.io.IOException("disconnected");
        });
        assertThrows(SessionCoordinator.Unchanged.class, () -> disconnected.refresh("refresh", "key"));
        assertThrows(java.util.concurrent.ExecutionException.class, () -> body(pending.get()));
    }

    @Test
    void aCauseLessIoFailureAfterRefreshBodyPublicationIsUncertain() {
        var disconnected = new IdentityHttpClient(ApiOrigin.parse("https://example.test"), request -> {
            consumeRefreshBody(request);
            throw new IOException("disconnected");
        });
        assertThrowsExactly(IOException.class, () -> disconnected.refresh("refresh", "key"));
    }

    @Test
    void onlyAPreForwardUnavailableProblemPreservesAPublishedRefresh() {
        var unavailable = new IdentityHttpClient(ApiOrigin.parse("https://example.test"), request -> {
            consumeRefreshBody(request);
            return new IdentityHttpClient.Response(503, response);
        });
        response = "{\"code\":\"RATE_LIMITER_UNAVAILABLE\"}".getBytes(StandardCharsets.UTF_8);
        assertThrows(SessionCoordinator.Unchanged.class, () -> unavailable.refresh("refresh", "key-1"));
        response = "{}".getBytes(StandardCharsets.UTF_8);
        assertThrowsExactly(IOException.class, () -> unavailable.refresh("refresh", "key-2"));
    }

    private static void consumeRefreshBody(HttpRequest request) {
        try {
            assertEquals("{\"refreshToken\":\"refresh\"}", body(request));
        } catch (Exception failure) {
            throw new AssertionError("Could not consume the request body", failure);
        }
    }

    @Test
    void rejectsUnsafePathsAndUnexpectedHeadersBeforeSendingBearer() {
        for (String path : List.of("https://other.test/api/v1/data", "//other.test/api/v1/data",
                "/api/../other", "/api/v1/data#fragment")) {
            assertThrows(java.io.IOException.class, () -> client.request(path, "GET", null, Map.of(), "token"));
        }
        assertThrows(java.io.IOException.class,
                () -> client.request("/api/v1/data", "GET", null, Map.of("Authorization", "override"), "token"));
        assertTrue(requests.isEmpty());
    }

    private static String body(HttpRequest request) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        CompletableFuture<Void> done = new CompletableFuture<>();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<ByteBuffer>() {
            public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
            public void onNext(ByteBuffer data) {
                byte[] bytes = new byte[data.remaining()];
                data.get(bytes);
                output.writeBytes(bytes);
            }
            public void onError(Throwable error) { done.completeExceptionally(error); }
            public void onComplete() { done.complete(null); }
        });
        done.get(5, java.util.concurrent.TimeUnit.SECONDS);
        return output.toString(StandardCharsets.UTF_8);
    }
}
