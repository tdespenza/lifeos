package com.lifeos.desktop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SessionCoordinatorTest {
    @TempDir Path home;
    private final Clock clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);

    @Test
    void loginAndRestartRotateAndLogout() throws Exception {
        requirePosix();
        var store = new FakeStore();
        var identity = new FakeIdentity();
        Path path = home.resolve("sessions");
        try (var ownership = owner(path)) {
            var session = new SessionCoordinator(ownership, store, identity, clock);
            session.login("user", "password", "name", true);
            assertTrue(identity.register);
            assertTrue(session.validateCurrent(session.generation()));
            assertTrue(session.isGenerationCurrent(session.generation()));
            assertEquals(200, session.request("/data", "GET", null, java.util.Map.of()).status());
        }
        try (var ownership = owner(path)) {
            var session = new SessionCoordinator(ownership, store, identity, clock);
            assertTrue(session.resume());
            assertEquals(1, identity.refreshes);
            assertTrue(session.validateCurrent(session.generation()));
            assertEquals(new SessionCoordinator.Logout(true, true, true), session.logout());
            assertFalse(session.validateCurrent(session.generation()));
        }
        try (var ownership = owner(path)) {
            assertFalse(new SessionCoordinator(ownership, store, identity, clock).resume());
        }
    }

    @Test
    void failedRotationIsNeverRetriedAfterRestart() throws Exception {
        requirePosix();
        var store = new FakeStore();
        var identity = new FakeIdentity();
        Path path = home.resolve("sessions");
        try (var ownership = owner(path)) {
            new SessionCoordinator(ownership, store, identity, clock).login("u", "p", "", false);
        }
        identity.failRefresh = true;
        try (var ownership = owner(path)) {
            assertThrows(IOException.class, () -> new SessionCoordinator(ownership, store, identity, clock).resume());
        }
        try (var ownership = owner(path)) {
            assertFalse(new SessionCoordinator(ownership, store, identity, clock).resume());
            assertEquals(1, identity.refreshes);
        }
    }

    @Test
    void unauthorizedResponseInvalidatesDurableSession() throws Exception {
        requirePosix();
        var store = new FakeStore();
        var identity = new FakeIdentity();
        Path path = home.resolve("sessions");
        try (var ownership = owner(path)) {
            var session = new SessionCoordinator(ownership, store, identity, clock);
            session.login("u", "p", "", false);
            identity.status = 401;
            assertThrows(IOException.class, () -> session.request("/data", "GET", null, java.util.Map.of()));
            assertFalse(session.validateCurrent(session.generation()));
        }
        try (var ownership = owner(path)) {
            assertFalse(new SessionCoordinator(ownership, store, identity, clock).resume());
        }
    }

    @Test
    void failedSecureStoreWriteNeverPublishesSession() throws Exception {
        requirePosix();
        var store = new FakeStore();
        store.failWrite = true;
        var identity = new FakeIdentity();
        Path path = home.resolve("sessions");
        try (var ownership = owner(path)) {
            var session = new SessionCoordinator(ownership, store, identity, clock);
            assertThrows(IOException.class, () -> session.login("u", "p", "", false));
            assertFalse(session.validateCurrent(session.generation()));
        }
        try (var ownership = owner(path)) {
            assertFalse(new SessionCoordinator(ownership, store, identity, clock).resume());
        }
    }

    @Test
    void logoutSeparatelyReportsRemoteAndSecureStoreFailures() throws Exception {
        requirePosix();
        var store = new FakeStore();
        var identity = new FakeIdentity();
        try (var ownership = owner(home.resolve("sessions"))) {
            var session = new SessionCoordinator(ownership, store, identity, clock);
            session.login("u", "p", "", false);
            identity.failRevoke = true;
            store.failDelete = true;
            assertEquals(new SessionCoordinator.Logout(true, false, false), session.logout());
            assertFalse(session.validateCurrent(session.generation()));
            assertFalse(session.resume());
        }
    }

    @Test
    void logoutInvalidatesWhileProtectedRequestIsInFlight() throws Exception {
        requirePosix();
        var store = new FakeStore();
        var identity = new FakeIdentity();
        try (var ownership = owner(home.resolve("sessions")); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var session = new SessionCoordinator(ownership, store, identity, clock);
            session.login("u", "p", "", false);
            long before = session.generation();
            identity.entered = new CountDownLatch(1);
            identity.release = new CountDownLatch(1);
            var request = executor.submit(() -> session.request("/data", "GET", null, java.util.Map.of()));
            assertTrue(identity.entered.await(5, TimeUnit.SECONDS));
            var logout = executor.submit(session::logout);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (session.generation() == before && System.nanoTime() < deadline) Thread.sleep(5);
            assertTrue(session.generation() != before);
            assertFalse(session.isGenerationCurrent(before));
            identity.release.countDown();
            assertThrows(java.util.concurrent.ExecutionException.class, () -> request.get(5, TimeUnit.SECONDS));
            assertTrue(logout.get(5, TimeUnit.SECONDS).invalidated());
        }
    }

    @Test
    void logoutRetainsPreviousBearerWhileRefreshIsInFlight() throws Exception {
        requirePosix();
        var store = new FakeStore();
        var identity = new FakeIdentity();
        identity.lifetime = 60;
        try (var ownership = owner(home.resolve("sessions")); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var session = new SessionCoordinator(ownership, store, identity, clock);
            session.login("u", "p", "", false);
            long before = session.generation();
            identity.entered = new CountDownLatch(1);
            identity.release = new CountDownLatch(1);
            identity.blockRefresh = true;
            var request = executor.submit(() -> session.request("/data", "GET", null, java.util.Map.of()));
            assertTrue(identity.entered.await(5, TimeUnit.SECONDS));
            var logout = executor.submit(session::logout);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (session.generation() == before && System.nanoTime() < deadline) Thread.sleep(5);
            assertTrue(session.generation() != before);
            identity.release.countDown();
            assertThrows(java.util.concurrent.ExecutionException.class, () -> request.get(5, TimeUnit.SECONDS));
            assertTrue(logout.get(5, TimeUnit.SECONDS).revoked());
        }
    }

    private void requirePosix() {
        Assumptions.assumeTrue(Files.getFileAttributeView(home, java.nio.file.attribute.PosixFileAttributeView.class) != null);
    }

    private SessionOwnership owner(Path path) throws IOException {
        return SessionOwnership.acquire(path, ApiOrigin.parse("https://example.test"));
    }

    private static final class FakeStore implements SessionCoordinator.SecureStore {
        SessionCoordinator.Stored stored;
        boolean failWrite;
        boolean failDelete;
        public SessionCoordinator.Stored read() { return stored; }
        public void write(SessionCoordinator.Stored value) throws IOException {
            if (failWrite) throw new IOException("write failed");
            stored = value;
        }
        public void delete() throws IOException {
            if (failDelete) throw new IOException("delete failed");
            stored = null;
        }
    }

    private static final class FakeIdentity implements SessionCoordinator.Identity {
        final UUID id = UUID.randomUUID();
        int refreshes;
        int status = 200;
        boolean register;
        boolean failRefresh;
        boolean failRevoke;
        boolean blockRefresh;
        long lifetime = 300;
        CountDownLatch entered;
        CountDownLatch release;
        public SessionCoordinator.Tokens login(String email, String password, String displayName, boolean register) {
            this.register = register;
            return tokens();
        }
        public SessionCoordinator.Tokens refresh(String refreshToken, String idempotencyKey) throws IOException {
            refreshes++;
            if (failRefresh) throw new IOException("ambiguous");
            if (blockRefresh) awaitRelease();
            return tokens();
        }
        public SessionCoordinator.Result request(String path, String method, String body,
                java.util.Map<String, String> headers, String bearer) throws IOException {
            if (entered != null) {
                awaitRelease();
            }
            return new SessionCoordinator.Result(status, "{}");
        }
        public void revoke(UUID sessionId, String bearer) throws IOException {
            if (failRevoke) throw new IOException("revoke failed");
        }
        private void awaitRelease() throws IOException {
            entered.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("timed out");
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted");
            }
        }
        private SessionCoordinator.Tokens tokens() {
            return new SessionCoordinator.Tokens(id, "access", "refresh", lifetime, 86400);
        }
    }
}
