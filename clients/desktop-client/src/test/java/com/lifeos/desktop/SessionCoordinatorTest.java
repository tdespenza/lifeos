package com.lifeos.desktop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SessionCoordinatorTest {
    @TempDir Path home;
    private Instant now = Instant.parse("2026-01-01T00:00:00Z");
    private final Clock clock = new Clock() {
        @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    };

    @Test
    void loginAndRestartRotateAndLogout() throws Exception {
        var store = new FakeStore();
        var identity = new FakeIdentity();
        Path path = home.resolve("sessions");
        try (var ownership = owner(path)) {
            var session = new SessionCoordinator(ownership, store, identity, clock);
            session.login("user", "password", "name", true);
            assertTrue(identity.register);
            assertTrue(session.canDisplay(session.generation()));
            assertTrue(session.isGenerationCurrent(session.generation()));
            assertEquals(200, session.request(session.generation(), "/data", "GET", null, java.util.Map.of()).status());
        }
        try (var ownership = owner(path)) {
            var session = new SessionCoordinator(ownership, store, identity, clock);
            assertTrue(session.resume());
            assertEquals(1, identity.refreshes);
            assertTrue(session.canDisplay(session.generation()));
            assertEquals(new SessionCoordinator.Logout(true, true, true, identity.id, false), session.beginLogout().get());
            assertFalse(session.canDisplay(session.generation()));
        }
        try (var ownership = owner(path)) {
            assertFalse(new SessionCoordinator(ownership, store, identity, clock).resume());
        }
    }

    @Test
    void failedRotationIsNeverRetriedAfterRestart() throws Exception {
        var store = new FakeStore();
        var identity = new FakeIdentity();
        Path path = home.resolve("sessions");
        try (var ownership = owner(path)) {
            new SessionCoordinator(ownership, store, identity, clock).login("u", "p", "", false);
        }
        identity.failRefresh = true;
        try (var ownership = owner(path)) {
            assertThrows(IOException.class, () -> new SessionCoordinator(ownership, store, identity, clock).resume());
            assertEquals(SessionOwnership.Phase.PENDING, ownership.read().phase());
        }
        try (var ownership = owner(path)) {
            assertFalse(new SessionCoordinator(ownership, store, identity, clock).resume());
            assertEquals(1, identity.refreshes);
        }
    }

    @Test
    void interruptedRotationCannotResumeEitherRecord() throws Exception {
        for (boolean afterWrite : new boolean[] {false, true}) {
            var store = new FakeStore();
            var identity = new FakeIdentity();
            Path path = home.resolve("sessions-" + afterWrite);
            try (var ownership = owner(path)) {
                new SessionCoordinator(ownership, store, identity, clock).login("u", "p", "", false);
            }
            try (var ownership = owner(path)) {
                if (afterWrite) store.interruptAfterWrite = true;
                else identity.interruptRefresh = true;
                var session = new SessionCoordinator(ownership, store, identity, clock);
                assertThrows(SimulatedExit.class, session::resume);
                assertFalse(session.canDisplay(session.generation()));
                assertEquals(SessionOwnership.Phase.PENDING, ownership.read().phase());
            }
            try (var ownership = owner(path)) {
                var session = new SessionCoordinator(ownership, store, identity, clock);
                assertFalse(session.resume());
                assertEquals(1, identity.refreshes);
                store.interruptAfterWrite = false;
                session.login("u", "p", "", false);
                assertTrue(session.canDisplay(session.generation()));
            }
        }
    }

    @Test
    void unauthorizedResponseInvalidatesDurableSession() throws Exception {
        var store = new FakeStore();
        var identity = new FakeIdentity();
        Path path = home.resolve("sessions");
        try (var ownership = owner(path)) {
            var session = new SessionCoordinator(ownership, store, identity, clock);
            session.login("u", "p", "", false);
            identity.status = 401;
            assertThrows(IOException.class, () -> session.request(session.generation(), "/data", "GET", null, java.util.Map.of()));
            assertFalse(session.canDisplay(session.generation()));
        }
        try (var ownership = owner(path)) {
            assertFalse(new SessionCoordinator(ownership, store, identity, clock).resume());
        }
    }

    @Test
    void failedSecureStoreWriteNeverPublishesSession() throws Exception {
        var store = new FakeStore();
        store.failWrite = true;
        var identity = new FakeIdentity();
        Path path = home.resolve("sessions");
        try (var ownership = owner(path)) {
            var session = new SessionCoordinator(ownership, store, identity, clock);
            assertThrows(IOException.class, () -> session.login("u", "p", "", false));
            assertFalse(session.canDisplay(session.generation()));
        }
        try (var ownership = owner(path)) {
            assertFalse(new SessionCoordinator(ownership, store, identity, clock).resume());
        }
    }

    @Test
    void malformedVaultRecordRequiresNewSignIn() throws Exception {
        var vault = new MemoryVault();
        var store = new NativeSessionStore(vault);
        var identity = new FakeIdentity();
        try (var ownership = owner(home.resolve("sessions"))) {
            var session = new SessionCoordinator(ownership, store, identity, clock);
            session.login("u", "p", "", false);
            vault.record = new byte[] {1, 2, 3};
            org.junit.jupiter.api.Assertions.assertThrowsExactly(IOException.class, session::resume);
            assertEquals(SessionOwnership.Phase.PENDING, ownership.read().phase());
            assertEquals(0, identity.refreshes);
            assertFalse(session.canDisplay(session.generation()));
            vault.record = new byte[] {1, 2, 3};
            session.login("u", "p", "", false);
            assertTrue(session.canDisplay(session.generation()));
            assertEquals(identity.id, store.read().sessionId);
        }
    }

    @Test
    void unavailableStoreBlocksFirstSignInAndCanResumeAfterUnlock() throws Exception {
        var store = new FakeStore();
        var identity = new FakeIdentity();
        Path path = home.resolve("sessions");
        try (var ownership = owner(path)) {
            var session = new SessionCoordinator(ownership, store, identity, clock);
            store.unavailable = true;
            assertThrows(IOException.class, session::resume);
            assertThrows(SessionCoordinator.Unchanged.class, () -> session.login("u", "p", "User", true));
            assertEquals(0, identity.logins);
            org.junit.jupiter.api.Assertions.assertNull(ownership.read());
            store.unavailable = false;
            session.login("u", "p", "", false);
        }
        try (var ownership = owner(path)) {
            var session = new SessionCoordinator(ownership, store, identity, clock);
            var saved = ownership.read();
            store.unavailable = true;
            assertThrows(SessionCoordinator.Unchanged.class, session::resume);
            assertEquals(saved, ownership.read());
            assertFalse(session.canDisplay(session.generation()));
            assertEquals(0, identity.refreshes);
            store.unavailable = false;
            session.recover(session.generation());
            assertTrue(session.canDisplay(session.generation()));
            assertEquals(1, identity.logins);
            assertEquals(1, identity.refreshes);
        }
    }

    @Test
    void referenceSurvivesRestartAndBlocksSignInUntilRetrieved() throws Exception {
        var store = new FakeStore();
        var identity = new FakeIdentity();
        Path path = home.resolve("sessions");
        try (var ownership = owner(path)) {
            var session = new SessionCoordinator(ownership, store, identity, clock);
            session.login("u", "p", "", false);
            store.unavailable = true;
            assertThrows(SessionCoordinator.Unchanged.class, session::resume);
            assertTrue(session.beginLogout().get().referencePending());
        }
        store.unavailable = false;
        try (var ownership = owner(path)) {
            var session = new SessionCoordinator(ownership, store, identity, clock);
            assertThrows(SessionCoordinator.ReferencePending.class, session::resume);
            var referenceOnly = ownership.read();
            assertEquals(SessionOwnership.Phase.REFERENCE_ONLY, referenceOnly.phase());
            assertThrows(SessionCoordinator.ReferencePending.class, () -> session.login("u", "p", "", false));
            assertThrows(SessionCoordinator.ReferencePending.class, () -> session.login("u", "p", "User", true));
            assertEquals(referenceOnly, ownership.read());
            assertFalse(session.canDisplay(session.generation()));
            assertEquals(1, identity.logins);
            assertEquals(0, identity.refreshes);
            assertTrue(identity.revocations.isEmpty());
            UUID reference = session.retrieveLogoutReference();
            assertEquals(identity.id, reference);
            assertEquals(referenceOnly, ownership.read());
            assertEquals(reference, session.completeLogoutReference(reference).sessionId());
            assertFalse(session.resume());
            session.login("u", "p", "", false);
            assertTrue(session.canDisplay(session.generation()));
        }
    }

    @Test
    void resumeRejectsRefreshForDifferentSession() throws Exception {
        var store = new FakeStore();
        var identity = new FakeIdentity();
        Path path = home.resolve("sessions");
        try (var ownership = owner(path)) {
            new SessionCoordinator(ownership, store, identity, clock).login("u", "p", "", false);
        }
        try (var ownership = owner(path)) {
            var session = new SessionCoordinator(ownership, store, identity, clock);
            identity.refreshSessionId = UUID.randomUUID();
            assertThrows(IOException.class, session::resume);
            assertEquals(1, identity.refreshes);
            assertFalse(session.canDisplay(session.generation()));
            assertEquals(SessionOwnership.Phase.PENDING, ownership.read().phase());
        }
    }

    @Test
    void explicitDiscardAllowsNewSignInWithoutResumingOldSession() throws Exception {
        var store = new FakeStore();
        var identity = new FakeIdentity();
        try (var ownership = owner(home.resolve("sessions"))) {
            var session = new SessionCoordinator(ownership, store, identity, clock);
            session.login("u", "p", "", false);
            store.unavailable = true;
            assertThrows(SessionCoordinator.Unchanged.class, session::resume);
            assertTrue(session.beginLogout().get().referencePending());
            assertTrue(session.beginLogout().get().referencePending());
            assertFalse(session.completeLogoutReference(null).referencePending());
            assertThrows(IOException.class, session::retrieveLogoutReference);
            store.unavailable = false;
            assertFalse(session.resume());
            assertEquals(0, identity.refreshes);
            assertTrue(identity.revocations.isEmpty());
            session.login("u", "p", "", false);
            assertTrue(session.canDisplay(session.generation()));
        }
    }

    @Test
    void logoutSeparatelyReportsRemoteAndSecureStoreFailures() throws Exception {
        for (boolean remoteFailure : new boolean[] {true, false}) {
            var store = new FakeStore();
            var identity = new FakeIdentity();
            try (var ownership = owner(home.resolve("sessions-" + remoteFailure))) {
                var session = new SessionCoordinator(ownership, store, identity, clock);
                session.login("u", "p", "", false);
                identity.failRevoke = remoteFailure;
                store.failDelete = !remoteFailure;
                assertEquals(new SessionCoordinator.Logout(true, !remoteFailure, remoteFailure, identity.id, false),
                        session.beginLogout().get());
                assertFalse(session.canDisplay(session.generation()));
            }
        }
    }

    @Test
    void logoutInvalidatesWhileProtectedRequestIsInFlight() throws Exception {
        var store = new FakeStore();
        var identity = new FakeIdentity();
        try (var ownership = owner(home.resolve("sessions")); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var session = new SessionCoordinator(ownership, store, identity, clock);
            session.login("u", "p", "", false);
            long before = session.generation();
            identity.entered = new CountDownLatch(1);
            identity.release = new CountDownLatch(1);
            var request = executor.submit(() -> session.request(session.generation(), "/data", "GET", null, java.util.Map.of()));
            assertTrue(identity.entered.await(5, TimeUnit.SECONDS));
            var logout = executor.submit(() -> session.beginLogout().get());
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
    void logoutRevokesWithSuccessorBearerWhenRefreshIsInFlight() throws Exception {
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
            now = now.plusSeconds(55);
            var request = executor.submit(() -> session.request(session.generation(), "/data", "GET", null, java.util.Map.of()));
            assertTrue(identity.entered.await(5, TimeUnit.SECONDS));
            var logout = executor.submit(() -> session.beginLogout().get());
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (session.generation() == before && System.nanoTime() < deadline) Thread.sleep(5);
            assertTrue(session.generation() != before);
            identity.release.countDown();
            assertThrows(java.util.concurrent.ExecutionException.class, () -> request.get(5, TimeUnit.SECONDS));
            assertTrue(logout.get(5, TimeUnit.SECONDS).revoked());
            assertEquals(java.util.List.of(identity.id + ":successor-access"), identity.revocations);
        }
    }

    @Test
    void idleValidationRejectsRevocationAndStoreReplacement() throws Exception {
        var store = new FakeStore();
        var identity = new FakeIdentity();
        try (var ownership = owner(home.resolve("sessions"))) {
            var session = new SessionCoordinator(ownership, store, identity, clock);
            session.login("u", "p", "", false);
            long first = session.generation();
            identity.status = 401;
            assertThrows(IOException.class, () -> session.validateRemotely(first));
            assertFalse(session.isGenerationCurrent(first));

            session.login("u", "p", "", false);
            long second = session.generation();
            store.stored = new SessionCoordinator.Stored(identity.id, "replacement", UUID.randomUUID());
            assertThrows(IOException.class, () -> session.request(second, "/data", "POST", "{}", java.util.Map.of()));
            assertFalse(session.canDisplay(second));
        }
    }

    @Test
    void neverReplaysAnAmbiguousMutation() throws Exception {
        var store = new FakeStore();
        var identity = new FakeIdentity();
        try (var ownership = owner(home.resolve("sessions"))) {
            var session = new SessionCoordinator(ownership, store, identity, clock);
            session.login("u", "p", "", false);
            long operation = session.generation();
            now = now.plusSeconds(280);
            identity.failRequest = true;
            assertThrows(IOException.class, () -> session.request(operation, "/data", "POST", "{}", java.util.Map.of()));
            assertEquals(1, identity.refreshes);
            assertEquals(1, identity.requests);
            assertTrue(session.canDisplay(operation));
        }
    }

    @Test
    void idleValidationPreservesCredentialAndDoesNotSpendRefreshes() throws Exception {
        var store = new FakeStore();
        var identity = new FakeIdentity();
        try (var ownership = owner(home.resolve("sessions"))) {
            var session = new SessionCoordinator(ownership, store, identity, clock);
            session.login("u", "p", "", false);
            long operation = session.generation();
            var saved = store.stored;
            var ready = ownership.read();
            now = now.plusSeconds(290);
            identity.status = 503;
            assertThrows(IOException.class, () -> session.validateRemotely(operation));
            assertEquals(saved, store.stored);
            assertEquals(ready, ownership.read());
            identity.status = 200;
            session.recover(operation);
            assertEquals(0, identity.refreshes);
            now = now.plusSeconds(11);
            assertThrows(IOException.class, () -> session.validateRemotely(operation));
            assertEquals(0, identity.refreshes);
            session.recover(operation);
            assertEquals(1, identity.refreshes);
            assertEquals("successor-access", identity.validatedBearer);
        }
    }

    private SessionOwnership owner(Path path) throws IOException {
        return SessionOwnership.acquire(path, ApiOrigin.parse("https://example.test"));
    }

    private static final class SimulatedExit extends Error { }

    private static final class FakeStore implements SessionCoordinator.SecureStore {
        SessionCoordinator.Stored stored;
        boolean failWrite;
        boolean interruptAfterWrite;
        boolean failDelete;
        boolean unavailable;
        public SessionCoordinator.Stored read() throws IOException {
            if (unavailable) throw new IOException("store locked");
            return stored;
        }
        public void write(SessionCoordinator.Stored value) throws IOException {
            if (failWrite) throw new IOException("write failed");
            stored = value;
            if (interruptAfterWrite) throw new SimulatedExit();
        }
        public void delete() throws IOException {
            if (failDelete) throw new IOException("delete failed");
            stored = null;
        }
    }

    private static final class MemoryVault implements NativeSessionStore.Vault {
        byte[] record;
        public byte[] read() { return record == null ? null : record.clone(); }
        public void write(byte[] bytes) { record = bytes.clone(); }
        public void delete() { record = null; }
    }

    private static final class FakeIdentity implements SessionCoordinator.Identity {
        final UUID id = UUID.randomUUID();
        UUID refreshSessionId = id;
        final java.util.List<String> revocations = new java.util.ArrayList<>();
        String currentBearer;
        String validatedBearer;
        int refreshes;
        int logins;
        int status = 200;
        boolean register;
        boolean failRefresh;
        boolean interruptRefresh;
        boolean failRevoke;
        boolean blockRefresh;
        boolean failRequest;
        int requests;
        long lifetime = 300;
        CountDownLatch entered;
        CountDownLatch release;
        public SessionCoordinator.Tokens login(String email, String password, String displayName, boolean register) {
            logins++;
            this.register = register;
            return tokens(id, "predecessor-access");
        }
        public SessionCoordinator.Tokens refresh(String refreshToken, String idempotencyKey) throws IOException {
            refreshes++;
            if (interruptRefresh) throw new SimulatedExit();
            if (failRefresh) throw new IOException("ambiguous");
            if (blockRefresh) awaitRelease();
            return tokens(refreshSessionId, "successor-access");
        }
        public SessionCoordinator.Result request(String path, String method, String body,
                java.util.Map<String, String> headers, String bearer) throws IOException {
            if (entered != null) {
                awaitRelease();
            }
            requests++;
            if (failRequest) throw new IOException("ambiguous request");
            return new SessionCoordinator.Result(status, "{}");
        }
        public void validateSession(String bearer) throws IOException {
            validatedBearer = bearer;
            if (!currentBearer.equals(bearer) || status == 401) throw new SessionCoordinator.Rejected();
            if (status != 200) throw new IOException("service unavailable");
        }
        public void revoke(UUID sessionId, String bearer) throws IOException {
            revocations.add(sessionId + ":" + bearer);
            if (failRevoke || !id.equals(sessionId) || !currentBearer.equals(bearer)) throw new IOException("revoke failed");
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
        private SessionCoordinator.Tokens tokens(UUID sessionId, String bearer) {
            currentBearer = bearer;
            return new SessionCoordinator.Tokens(sessionId, bearer, "refresh", lifetime, 86400);
        }
    }
}
