package com.lifeos.desktop;

import static com.lifeos.desktop.NativeSessionStore.UNAVAILABLE_GUIDANCE;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/** Owns one process's desktop session; blocking operations run outside the JavaFX thread. */
final class SessionCoordinator implements AutoCloseable {
    private final SessionOwnership ownership;
    private final SecureStore store;
    private final Identity identity;
    private final Clock clock;
    private final AtomicLong generation = new AtomicLong();
    private final Object stateGuard = new Object();
    private volatile Active active;
    private PendingLogout logout;

    SessionCoordinator(SessionOwnership ownership, SecureStore store, Identity identity, Clock clock) {
        this.ownership = ownership;
        this.store = store;
        this.identity = identity;
        this.clock = clock;
    }

    @Override
    public synchronized void close() throws IOException {
        begin();
        ownership.close();
    }

    synchronized boolean resume() throws IOException {
        return restore(begin());
    }

    private boolean restore(long operation) throws IOException {
        Stored stored;
        SessionOwnership.Marker marker = null;
        try {
            marker = ownership.read();
            if (marker == null) {
                checkStoreAvailable();
                return false;
            }
            stored = switch (marker.phase()) {
                case READY -> matchingRecord(marker);
                case REFERENCE_ONLY -> throw new ReferencePending();
                case PENDING -> {
                    // An interrupted operation may have left its predecessor in the vault.
                    checkStoreAvailable();
                    if (!deleteCredential()) throw new StorageUnavailable();
                    yield null;
                }
            };
        } catch (ReferencePending pending) {
            throw pending;
        } catch (StorageUnavailable exception) {
            // Nothing was sent to Identity. A locked vault can be retried after it is unlocked.
            if (marker != null && marker.phase() == SessionOwnership.Phase.READY) {
                throw new Unchanged(UNAVAILABLE_GUIDANCE);
            }
            throw new IOException(UNAVAILABLE_GUIDANCE);
        } catch (IOException exception) {
            throw new IOException(message(invalidate(operation), "Saved session unavailable. Sign in again."));
        }
        if (stored == null) return false;
        rotate(stored, operation);
        return true;
    }

    synchronized void login(String email, String password, String displayName, boolean register) throws IOException {
        long operation = generation.get();
        ownership.requireLock();
        try {
            checkStoreAvailable();
        } catch (StorageUnavailable exception) {
            throw new Unchanged(UNAVAILABLE_GUIDANCE);
        }
        establish(operation, true, "Sign-in could not be completed. Check your details and try again.",
                () -> identity.login(email, password, displayName, register));
    }

    synchronized Result request(long operation, String path, String method, String body, Map<String, String> headers)
            throws IOException {
        Active current = prepareRequest(operation);
        Result result = identity.request(path, method, body, headers, current.accessToken);
        if (result.status == 401) {
            requireUsable(current);
            throw end(operation, "Session ended. Sign in again.");
        }
        checkResponse(operation, current);
        return result;
    }

    synchronized void validateRemotely(long operation) throws IOException {
        Active current = requireActive(operation);
        requireStored(current, operation);
        validate(operation, current);
    }

    synchronized void recover(long operation) throws IOException {
        requireGeneration(operation);
        Active current = active;
        if (current == null) {
            if (!restore(operation)) throw end(operation, "Saved session unavailable. Sign in again.");
            return;
        }
        Stored stored = requireStored(current, operation);
        if (!isUsable(current)) {
            rotate(stored, operation);
            current = requireActive(operation);
        }
        validate(operation, current);
    }

    private void validate(long operation, Active current) throws IOException {
        requireUsable(current);
        requireGeneration(operation);
        try {
            identity.validateSession(current.accessToken);
        } catch (Rejected exception) {
            // If the bearer expired during the read, let refresh settle the saved session.
            requireUsable(current);
            throw end(operation, "Session ended. Sign in again.");
        } catch (IOException exception) {
            throw new IOException("Session could not be verified. Retry when LifeOS is available.");
        }
        checkResponse(operation, current);
    }

    private Active prepareRequest(long operation) throws IOException {
        Active current = requireActive(operation);
        Stored stored = requireStored(current, operation);
        if (!clock.instant().isBefore(current.refreshAt)) {
            rotate(stored, operation);
            current = requireActive(operation);
            requireStored(current, operation);
        }
        requireGeneration(operation);
        requireUsable(current);
        return current;
    }

    private void checkResponse(long operation, Active current) throws IOException {
        requireGeneration(operation);
        requireStored(current, operation);
        requireGeneration(operation);
        requireUsable(current);
    }

    /** Fences pending callbacks before waiting for serialized logout work. */
    Supplier<Logout> beginLogout() {
        synchronized (stateGuard) {
            long current = generation.get();
            var pending = new PendingLogout(current, active);
            generation.incrementAndGet();
            active = null;
            logout = pending;
            return () -> finishLogout(pending);
        }
    }

    private synchronized Logout finishLogout(PendingLogout pending) {
        synchronized (stateGuard) {
            if (logout != pending || generation.get() != pending.previousOperation + 1) {
                return new Logout(false, false, false, null, false);
            }
            logout = null;
        }
        boolean invalidated = false;
        boolean revoked = false;
        UUID sessionId = pending.bearer == null ? null : pending.bearer.sessionId;
        if (sessionId == null) {
            try {
                SessionOwnership.Marker marker = ownership.read();
                if (marker != null && marker.phase() == SessionOwnership.Phase.REFERENCE_ONLY) return Logout.deferred();
                if (marker != null && marker.phase() == SessionOwnership.Phase.READY) {
                    try {
                        sessionId = matchingRecord(marker).sessionId;
                    } catch (StorageUnavailable unavailable) {
                        // Keep the vault record only so its ID can be read after unlocking.
                        ownership.write(SessionOwnership.Phase.REFERENCE_ONLY, marker.generation());
                        return Logout.deferred();
                    }
                }
            } catch (IOException ignored) {
                // Try ordinary invalidation even if the saved reference cannot be recovered.
            }
        }
        try {
            ownership.write(SessionOwnership.Phase.PENDING, UUID.randomUUID());
            invalidated = true;
        } catch (IOException ignored) {
            // Still try both cleanup operations; the result must expose this failure.
        }
        if (pending.bearer != null) revoked = revokeQuietly(pending.bearer.sessionId, pending.bearer.accessToken);
        return new Logout(invalidated, revoked, deleteCredential(), sessionId, false);
    }

    synchronized UUID retrieveLogoutReference() throws IOException {
        return readLogoutReference(requirePendingReference());
    }

    private UUID readLogoutReference(SessionOwnership.Marker marker) throws IOException {
        try {
            return matchingRecord(marker).sessionId;
        } catch (StorageUnavailable unavailable) {
            throw new IOException(UNAVAILABLE_GUIDANCE);
        } catch (IOException invalidRecord) {
            throw new IOException("No signed-out session reference is available in the credential store.");
        }
    }

    synchronized Logout completeLogoutReference(UUID copiedReference) throws IOException {
        SessionOwnership.Marker marker = requirePendingReference();
        if (copiedReference != null && !copiedReference.equals(readLogoutReference(marker))) {
            throw new IOException("The saved session reference has changed.");
        }
        ownership.write(SessionOwnership.Phase.PENDING, UUID.randomUUID());
        return new Logout(true, false, deleteCredential(), copiedReference, false);
    }

    private SessionOwnership.Marker requirePendingReference() throws IOException {
        SessionOwnership.Marker marker = ownership.read();
        if (marker == null || marker.phase() != SessionOwnership.Phase.REFERENCE_ONLY) {
            throw new IOException("No signed-out session reference is available.");
        }
        return marker;
    }

    private boolean deleteCredential() {
        try {
            ownership.requireLock();
            store.delete();
            return true;
        } catch (IOException failure) {
            return false;
        }
    }

    /** Nonblocking check used before showing protected UI. */
    boolean isGenerationCurrent(long operation) {
        return generation.get() == operation && active != null;
    }

    boolean canDisplay(long operation) {
        Active current = active;
        return current != null && generation.get() == operation && isUsable(current);
    }

    private boolean isUsable(Active current) {
        return clock.instant().isBefore(current.expiresAt);
    }

    private void requireUsable(Active current) throws IOException {
        if (!isUsable(current)) throw new IOException("Access expired. Retry to resume your saved sign-in.");
    }

    long generation() {
        return generation.get();
    }

    private void rotate(Stored stored, long operation) throws IOException {
        establish(operation, false, "Session could not be resumed. Sign in again.", () -> {
            Tokens tokens = identity.refresh(stored.refreshToken, UUID.randomUUID().toString());
            if (tokens == null || !stored.sessionId.equals(tokens.sessionId)) {
                throw new IOException("Invalid session response.");
            }
            return tokens;
        });
    }

    private void establish(long operation, boolean replacing, String failure, TokenRequest request) throws IOException {
        requireGeneration(operation);
        UUID next = UUID.randomUUID();
        Tokens tokens = null;
        SessionOwnership.Marker previous = null;
        try {
            previous = ownership.read();
            if (previous != null && previous.phase() == SessionOwnership.Phase.REFERENCE_ONLY) throw new ReferencePending();
            ownership.write(SessionOwnership.Phase.PENDING, next);
            requireGeneration(operation);
            Instant startedAt = clock.instant();
            tokens = request.send();
            commit(tokens, next, operation, startedAt, replacing);
        } catch (ReferencePending pending) {
            throw pending;
        } catch (Unchanged rejection) {
            if (previous != null && previous.phase() == SessionOwnership.Phase.READY) {
                try {
                    requireGeneration(operation);
                    ownership.write(previous.phase(), previous.generation());
                } catch (IOException restoreFailure) {
                    throw end(operation, "Saved session could not be recovered. Sign in again.");
                }
            }
            throw rejection;
        } catch (IOException exception) {
            IOException error = end(operation, exception instanceof StorageUnavailable ? UNAVAILABLE_GUIDANCE : failure);
            if (tokens != null && !retainForLogout(operation, tokens)) {
                revokeQuietly(tokens.sessionId, tokens.accessToken);
            }
            throw error;
        }
    }

    private boolean retainForLogout(long operation, Tokens tokens) {
        synchronized (stateGuard) {
            if (logout == null || logout.previousOperation != operation) return false;
            logout.bearer = new Revocation(tokens.sessionId, tokens.accessToken);
            return true;
        }
    }

    private void commit(Tokens tokens, UUID next, long operation, Instant startedAt, boolean replacing)
            throws IOException {
        if (tokens == null) throw new IOException("Invalid session response.");
        Instant expiry = startedAt.plusSeconds(tokens.expiresInSeconds);
        Instant refresh = expiry.minusSeconds(Math.min(60, Math.max(1, tokens.expiresInSeconds / 5)));
        requireGeneration(operation);
        SessionOwnership.Marker pending = new SessionOwnership.Marker(SessionOwnership.Phase.PENDING, next);
        if (!pending.equals(ownership.read())) throw new IOException("Session storage changed");
        try {
            store.write(new Stored(tokens.sessionId, tokens.refreshToken, next));
        } catch (IOException failure) {
            throw new StorageUnavailable();
        }
        requireGeneration(operation);
        ownership.write(SessionOwnership.Phase.READY, next);
        var candidate = new Active(tokens.sessionId, tokens.accessToken, next, expiry, refresh);
        if (!tokens.refreshToken.equals(readActiveRecord(candidate).refreshToken)) {
            throw new IOException("Session storage changed");
        }
        synchronized (stateGuard) {
            if (generation.get() == operation && clock.instant().isBefore(expiry)) {
                active = candidate;
                if (replacing) generation.incrementAndGet();
                return;
            }
        }
        ownership.write(SessionOwnership.Phase.PENDING, next);
        throw new IOException("Session operation expired or was cancelled");
    }

    private void requireGeneration(long operation) throws IOException {
        if (generation.get() != operation) throw new IOException("Session operation was cancelled.");
    }

    private Active requireActive(long operation) throws IOException {
        requireGeneration(operation);
        Active value = active;
        if (value == null) throw new IOException("Sign in to continue.");
        return value;
    }

    private Stored requireStored(Active current, long operation) throws IOException {
        try {
            return readActiveRecord(current);
        } catch (StorageUnavailable exception) {
            throw end(operation, UNAVAILABLE_GUIDANCE);
        } catch (IOException exception) {
            throw end(operation, "Saved session changed. Sign in again.");
        }
    }

    private Stored readActiveRecord(Active current) throws IOException {
        SessionOwnership.Marker marker = ownership.read();
        if (!new SessionOwnership.Marker(SessionOwnership.Phase.READY, current.generation).equals(marker)) {
            throw new IOException("Session storage changed.");
        }
        Stored stored = matchingRecord(marker);
        if (!current.sessionId.equals(stored.sessionId)) throw new IOException("Session storage changed.");
        return stored;
    }

    private Stored matchingRecord(SessionOwnership.Marker marker) throws IOException {
        Stored stored = readStore();
        if (stored == null || stored.sessionId == null || !NativeSessionStore.validRefresh(stored.refreshToken)
                || !marker.generation().equals(stored.generation)) {
            throw new IOException("Session storage changed.");
        }
        return stored;
    }

    private void checkStoreAvailable() throws StorageUnavailable {
        try {
            readStore();
        } catch (NativeSessionStore.InvalidRecord ignored) {
            // A new sign-in can replace a malformed record.
        }
    }

    private Stored readStore() throws StorageUnavailable, NativeSessionStore.InvalidRecord {
        try {
            return store.read();
        } catch (NativeSessionStore.InvalidRecord invalid) {
            throw invalid;
        } catch (IOException failure) {
            throw new StorageUnavailable();
        }
    }

    private boolean revokeQuietly(UUID sessionId, String bearer) {
        try {
            ownership.requireLock();
            identity.revoke(sessionId, bearer);
            return true;
        } catch (IOException ignored) {
            return false;
        }
    }

    private IOException end(long operation, String failure) {
        return new IOException(message(invalidate(operation), failure));
    }

    private boolean invalidate(long operation) {
        boolean invalidated;
        synchronized (stateGuard) {
            invalidated = generation.compareAndSet(operation, operation + 1);
            if (invalidated) active = null;
        }
        if (invalidated) {
            boolean marked = false;
            try {
                ownership.write(SessionOwnership.Phase.PENDING, UUID.randomUUID());
                marked = true;
            } catch (IOException ignored) {
                // Try removing the credential even if marker persistence failed.
            }
            boolean deleted = deleteCredential();
            return marked || deleted;
        }
        return true;
    }

    private static String message(boolean invalidated, String fallback) {
        return invalidated ? fallback : "Local session cleanup could not be confirmed. Contact your LifeOS administrator for help revoking this desktop session.";
    }

    private long begin() {
        synchronized (stateGuard) {
            active = null;
            logout = null;
            return generation.incrementAndGet();
        }
    }

    static final class Rejected extends IOException { }

    static final class ReferencePending extends IOException { }

    private static final class StorageUnavailable extends IOException { }

    /** A token request could not change an existing server session. */
    static class Unchanged extends IOException {
        Unchanged(String message) { super(message); }
    }

    static final class SessionCapacityReached extends Unchanged {
        SessionCapacityReached() {
            super("Your account cannot open another session. Resume an existing session and use the guide to revoke a session. "
                    + "Keep any usable access token until revocation is confirmed. "
                    + "If you have no usable session, retry after one expires. "
                    + "Contact your LifeOS administrator if the limit persists.");
        }
    }

    private static final class PendingLogout {
        private final long previousOperation;
        private Revocation bearer;

        PendingLogout(long previousOperation, Active previous) {
            this.previousOperation = previousOperation;
            this.bearer = previous == null ? null : new Revocation(previous.sessionId, previous.accessToken);
        }
    }

    private record Revocation(UUID sessionId, String accessToken) {
        @Override public String toString() { return "Revocation[redacted]"; }
    }

    interface SecureStore {
        Stored read() throws IOException;
        void write(Stored stored) throws IOException;
        void delete() throws IOException;
    }

    private interface TokenRequest {
        Tokens send() throws IOException;
    }

    interface Identity {
        Tokens login(String email, String password, String displayName, boolean register) throws IOException;
        Tokens refresh(String refreshToken, String idempotencyKey) throws IOException;
        Result request(String path, String method, String body, Map<String, String> headers, String bearer) throws IOException;
        void validateSession(String bearer) throws IOException;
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
            if (sessionId == null || accessToken == null || !accessToken.matches("[A-Za-z0-9._~+/-]{1,8192}={0,2}")
                    || !NativeSessionStore.validRefresh(refreshToken) || expiresInSeconds <= 0 || expiresInSeconds > 86_400
                    || refreshExpiresInSeconds <= 0 || refreshExpiresInSeconds > 31_536_000) {
                throw new IllegalArgumentException("Invalid session credentials.");
            }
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
    record Logout(boolean invalidated, boolean revoked, boolean deleted, UUID sessionId, boolean referencePending) {
        static Logout deferred() { return new Logout(true, false, false, null, true); }
        @Override public String toString() { return "Logout[redacted]"; }
    }
    private record Active(UUID sessionId, String accessToken, UUID generation, Instant expiresAt, Instant refreshAt) {
        @Override public String toString() { return "Active[redacted]"; }
    }
}
