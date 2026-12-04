package com.lifeos.desktop;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/** Owns one process's desktop session; blocking operations run outside the JavaFX thread. */
final class SessionCoordinator {
    private final SessionOwnership ownership;
    private final SecureStore store;
    private final Identity identity;
    private final Clock clock;
    private final AtomicLong generation = new AtomicLong();
    private final Object stateGuard = new Object();
    private volatile Active active;

    SessionCoordinator(SessionOwnership ownership, SecureStore store, Identity identity, Clock clock) {
        this.ownership = ownership;
        this.store = store;
        this.identity = identity;
        this.clock = clock;
    }

    synchronized boolean resume() throws IOException {
        long operation = begin();
        SessionOwnership.Marker marker = ownership.read();
        if (marker == null || marker.phase() != SessionOwnership.Phase.READY) return false;
        Stored stored;
        try {
            stored = store.read();
        } catch (IOException exception) {
            throw new IOException(message(invalidate(operation), "Session storage unavailable; sign in again"));
        }
        if (!valid(stored) || !marker.generation().equals(stored.generation)) return false;
        rotate(stored, operation);
        return true;
    }

    synchronized void login(String email, String password, String displayName, boolean register) throws IOException {
        long operation = begin();
        UUID next = UUID.randomUUID();
        try {
            ownership.write(SessionOwnership.Phase.PENDING, next);
            Tokens tokens = identity.login(email, password, displayName, register);
            commit(tokens, next, operation);
        } catch (IOException | RuntimeException exception) {
            throw new IOException(message(invalidate(operation), "Sign-in could not be completed; try again"));
        }
    }

    synchronized Result request(String path, String method, String body, Map<String, String> headers) throws IOException {
        long operation = generation.get();
        Active current = requireActive(operation);
        Stored stored = requireStored(current, operation);
        if (!clock.instant().isBefore(current.expiresAt)) {
            rotate(stored, operation);
            current = requireActive(operation);
            requireStored(current, operation);
        }
        Result result;
        try {
            result = identity.request(path, method, body, headers, current.accessToken);
        } catch (IOException exception) {
            throw new IOException(message(invalidate(operation), "Session unavailable; sign in again"));
        }
        if (result.status == 401) {
            throw new IOException(message(invalidate(operation), "Session ended; sign in again"));
        }
        requireActive(operation);
        requireStored(current, operation);
        return result;
    }

    /** Hides the session immediately, even while another operation is blocked on the network. */
    Logout logout() {
        Active captured;
        long operation;
        synchronized (stateGuard) {
            captured = active;
            operation = generation.incrementAndGet();
            active = null;
        }
        return finishLogout(captured, operation);
    }

    private synchronized Logout finishLogout(Active captured, long operation) {
        if (generation.get() != operation) return new Logout(false, false, false);
        boolean invalidated = false;
        boolean revoked = false;
        boolean deleted = false;
        try {
            ownership.write(SessionOwnership.Phase.PENDING, UUID.randomUUID());
            invalidated = true;
        } catch (IOException ignored) {
            // Still try both cleanup operations; the result must expose this failure.
        }
        if (captured != null) {
            try {
                identity.revoke(captured.sessionId, captured.accessToken);
                revoked = true;
            } catch (IOException ignored) {
                // Local invalidation is independent of remote revocation.
            }
        }
        try {
            store.delete();
            deleted = true;
        } catch (IOException ignored) {
            // The pending marker blocks resumption if it was persisted.
        }
        return new Logout(invalidated, revoked, deleted);
    }

    /** May access the secure store; call off the JavaFX thread. */
    synchronized boolean validateCurrent(long operation) throws IOException {
        Active current = active;
        if (generation.get() != operation || current == null) return false;
        if (!clock.instant().isBefore(current.expiresAt)) {
            if (!invalidate(operation)) throw new IOException(message(false, ""));
            return false;
        }
        requireStored(current, operation);
        return generation.get() == operation && active == current;
    }

    /** A nonblocking final callback check after off-thread validation. */
    boolean isGenerationCurrent(long operation) {
        synchronized (stateGuard) {
            return generation.get() == operation && active != null;
        }
    }

    long generation() {
        return generation.get();
    }

    private void rotate(Stored stored, long operation) throws IOException {
        UUID next = UUID.randomUUID();
        try {
            ownership.write(SessionOwnership.Phase.PENDING, next);
            Tokens tokens = identity.refresh(stored.refreshToken, UUID.randomUUID().toString());
            if (!stored.sessionId.equals(tokens.sessionId)) throw new IOException("Invalid session response");
            commit(tokens, next, operation);
        } catch (IOException | RuntimeException exception) {
            throw new IOException(message(invalidate(operation), "Session could not be resumed; sign in again"));
        }
    }

    private void commit(Tokens tokens, UUID next, long operation) throws IOException {
        if (tokens == null || tokens.sessionId == null || tokens.accessToken == null || tokens.accessToken.isBlank()
                || tokens.refreshToken == null || tokens.refreshToken.isBlank() || tokens.expiresInSeconds <= 0
                || tokens.expiresInSeconds > 86400 || tokens.refreshExpiresInSeconds <= 0
                || tokens.refreshExpiresInSeconds > 31536000) throw new IOException("Invalid session response");
        if (generation.get() != operation) throw new IOException("Session operation was cancelled");
        // Account for response transit and never use a token near its expiry.
        Instant deadline = clock.instant().plusSeconds(Math.max(0, tokens.expiresInSeconds - 60));
        store.write(new Stored(tokens.sessionId, tokens.refreshToken, next));
        if (generation.get() != operation) throw new IOException("Session operation was cancelled");
        ownership.write(SessionOwnership.Phase.READY, next);
        synchronized (stateGuard) {
            if (generation.get() == operation) {
                active = new Active(tokens.sessionId, tokens.accessToken, next, deadline);
                return;
            }
        }
        ownership.write(SessionOwnership.Phase.PENDING, UUID.randomUUID());
        throw new IOException("Session operation was cancelled");
    }

    private Active requireActive(long operation) throws IOException {
        Active value = active;
        if (generation.get() != operation || value == null) throw new IOException("Sign in to continue");
        return value;
    }

    private Stored requireStored(Active current, long operation) throws IOException {
        try {
            SessionOwnership.Marker marker = ownership.read();
            Stored stored = store.read();
            if (marker == null || marker.phase() != SessionOwnership.Phase.READY || !valid(stored)
                    || !current.generation.equals(marker.generation())
                    || !current.generation.equals(stored.generation) || !current.sessionId.equals(stored.sessionId)) {
                throw new IOException("Session storage changed");
            }
            return stored;
        } catch (IOException exception) {
            throw new IOException(message(invalidate(operation), "Session storage unavailable; sign in again"));
        }
    }

    private boolean invalidate(long operation) {
        boolean invalidated;
        synchronized (stateGuard) {
            invalidated = generation.compareAndSet(operation, operation + 1);
            if (invalidated) active = null;
        }
        if (invalidated) {
            boolean marked = false;
            boolean deleted = false;
            try {
                ownership.write(SessionOwnership.Phase.PENDING, UUID.randomUUID());
                marked = true;
            } catch (IOException ignored) {
                // Try removing the credential even if marker persistence failed.
            }
            try {
                store.delete();
                deleted = true;
            } catch (IOException ignored) {
                // A durable pending marker still blocks this record from resuming.
            }
            return marked || deleted;
        }
        return true;
    }

    private static String message(boolean invalidated, String fallback) {
        return invalidated ? fallback : "Local session cleanup could not be confirmed; revoke this device from another client.";
    }

    private static boolean valid(Stored stored) {
        return stored != null && stored.sessionId != null && stored.generation != null
                && stored.refreshToken != null && !stored.refreshToken.isBlank();
    }

    private long begin() {
        synchronized (stateGuard) {
            active = null;
            return generation.incrementAndGet();
        }
    }

    interface SecureStore {
        Stored read() throws IOException;
        void write(Stored stored) throws IOException;
        void delete() throws IOException;
    }

    interface Identity {
        Tokens login(String email, String password, String displayName, boolean register) throws IOException;
        Tokens refresh(String refreshToken, String idempotencyKey) throws IOException;
        Result request(String path, String method, String body, Map<String, String> headers, String bearer) throws IOException;
        void revoke(UUID sessionId, String bearer) throws IOException;
    }

    static final class Stored {
        final UUID sessionId;
        final String refreshToken;
        final UUID generation;
        Stored(UUID sessionId, String refreshToken, UUID generation) {
            this.sessionId = sessionId;
            this.refreshToken = refreshToken;
            this.generation = generation;
        }
    }

    static final class Tokens {
        final UUID sessionId;
        final String accessToken;
        final String refreshToken;
        final long expiresInSeconds;
        final long refreshExpiresInSeconds;
        Tokens(UUID sessionId, String accessToken, String refreshToken, long expiresInSeconds, long refreshExpiresInSeconds) {
            this.sessionId = sessionId;
            this.accessToken = accessToken;
            this.refreshToken = refreshToken;
            this.expiresInSeconds = expiresInSeconds;
            this.refreshExpiresInSeconds = refreshExpiresInSeconds;
        }
    }

    record Result(int status, String body) {
        @Override public String toString() { return "Result[status=" + status + ", body=[redacted]]"; }
    }
    record Logout(boolean invalidated, boolean revoked, boolean deleted) { }
    private record Active(UUID sessionId, String accessToken, UUID generation, Instant expiresAt) {
        @Override public String toString() { return "Active[redacted]"; }
    }
}
