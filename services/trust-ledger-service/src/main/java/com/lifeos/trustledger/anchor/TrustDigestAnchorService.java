package com.lifeos.trustledger.anchor;

import com.lifeos.trustledger.access.TrustSubject;
import io.micrometer.core.instrument.Timer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.transaction.support.TransactionTemplate;

/** Durable digest-only anchoring for bounded non-document artifacts such as Media summaries. */
@Service
public class TrustDigestAnchorService {

    private static final int TRANSACTION_TIMEOUT_SECONDS = 5;
    private final TrustDigestAnchorRequestRepository repository;
    private final TrustAnchorClient client;
    private final Clock clock;
    private final TransactionTemplate transaction;
    private final TrustAnchorMetrics metrics;
    private final TrustRootAnchorOutbox rootOutbox;
    private final JdbcClient db;

    public TrustDigestAnchorService(
            TrustDigestAnchorRequestRepository repository,
            TrustAnchorClient client,
            Clock clock,
            PlatformTransactionManager transactionManager,
            TrustAnchorMetrics metrics,
            TrustRootAnchorOutbox rootOutbox,
            JdbcClient db) {
        this.repository = repository;
        this.client = client;
        this.clock = clock;
        this.metrics = metrics;
        this.rootOutbox = rootOutbox;
        this.db = db;
        transaction = new TransactionTemplate(transactionManager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
    }

    public TrustDigestAnchorResult anchor(
            TrustSubject subject,
            String subjectType,
            UUID subjectId,
            long subjectVersion,
            String digestSha256,
            String idempotencyKey) {
        Timer.Sample sample = metrics.start();
        String outcome = "failed";
        UUID claimedRequestId = null;
        try {
            validateDigest(digestSha256);
            String keyHash = hashKey(requireKey(idempotencyKey));
            Claim claim = claim(
                    subject, subjectType, subjectId, subjectVersion, digestSha256, keyHash);
            TrustDigestAnchorRequest request = claim.request();
            claimedRequestId = request.getRequestId();
            if (request.getState() == TrustDigestAnchorState.CONFIRMED
                    || !claim.shouldSubmit()) {
                outcome = request.getState().name().toLowerCase(java.util.Locale.ROOT);
                return TrustDigestAnchorResult.from(request);
            }
            TrustAnchorClient.AnchorResult submitted = client.anchorDigest(digestSha256);
            TrustDigestAnchorResult result = complete(subject, request.getRequestId(), submitted);
            outcome = result.state().name().toLowerCase(java.util.Locale.ROOT);
            return result;
        } catch (TrustAnchorIdempotencyConflictException exception) {
            outcome = "conflict";
            throw exception;
        } catch (TrustAnchorUnavailableException exception) {
            outcome = "unavailable";
            if (claimedRequestId != null) {
                reset(subject, claimedRequestId, "EXTERNAL_ANCHOR_UNAVAILABLE");
            }
            throw exception;
        } catch (RuntimeException exception) {
            if (claimedRequestId != null) {
                reset(subject, claimedRequestId, "EXTERNAL_ANCHOR_FAILED");
            }
            throw new TrustAnchorUnavailableException(exception);
        } finally {
            metrics.stop(sample, "digest", outcome);
        }
    }

    public TrustDigestAnchorResult status(TrustSubject subject, UUID requestId) {
        return repository.findForRead(requestId, subject.accountId(), subject.tenantId())
                .map(TrustDigestAnchorResult::from)
                .orElseThrow(TrustAnchorUnavailableException::new);
    }

    public TrustRootAnchorStatus requestRoot(TrustSubject subject, String root, String idempotencyKey) {
        validateDigest(root);
        if ("0".repeat(64).equals(root)) {
            throw new IllegalArgumentException("root must be nonzero");
        }
        String keyHash = hashKey(requireKey(idempotencyKey));
        var candidate = TrustDigestAnchorRequest.merkleRoot(subject.accountId(), subject.tenantId(),
                root, keyHash, clock.instant());
        try {
            return Objects.requireNonNull(transaction.execute(status -> reserveRoot(subject, candidate)));
        } catch (DataAccessException | TransactionTimedOutException failure) {
            throw new TrustAnchorUnavailableException(failure);
        }
    }

    private TrustRootAnchorStatus reserveRoot(TrustSubject subject, TrustDigestAnchorRequest candidate) {
        // A PostgreSQL conflict waits for the winner. The next statement can read that committed
        // row without an ORM constraint exception that might log private key-scope fields.
        int inserted = db.sql("""
                INSERT INTO trust_digest_anchor_request
                    (request_id, owner_account_id, tenant_id, subject_type, subject_id, subject_version,
                     digest_sha256, idempotency_key_hash, state, created_at, updated_at)
                VALUES (:request, :owner, :tenant, :kind, :subject, :version, :root, :keyHash, :state, :created, :created)
                ON CONFLICT DO NOTHING
                """).param("request", candidate.getRequestId()).param("owner", candidate.getOwnerAccountId())
                .param("tenant", candidate.getTenantId()).param("kind", candidate.getSubjectType())
                .param("subject", candidate.getSubjectId()).param("version", candidate.getSubjectVersion())
                .param("root", candidate.getDigestSha256()).param("keyHash", candidate.getIdempotencyKeyHash())
                .param("state", candidate.getState().name())
                .param("created", candidate.getCreatedAt().atOffset(java.time.ZoneOffset.UTC)).update();
        if (inserted == 1) {
            rootOutbox.enqueue(candidate.getRequestId(), TrustRootAnchorTrace.capture());
            return new TrustRootAnchorStatus(candidate.getRequestId(), candidate.getState(), null, null, null, null, null);
        }

        var winner = repository
                .findByOwnerAccountIdAndTenantIdAndSubjectTypeAndSubjectIdAndSubjectVersionAndIdempotencyKeyHash(
                        candidate.getOwnerAccountId(), candidate.getTenantId(), candidate.getSubjectType(),
                        candidate.getSubjectId(), candidate.getSubjectVersion(), candidate.getIdempotencyKeyHash())
                .orElseThrow(TrustAnchorUnavailableException::new);
        if (!winner.matches(candidate.getDigestSha256(), candidate.getSubjectVersion())) {
            throw new TrustAnchorIdempotencyConflictException();
        }
        return rootStatus(subject, winner.getRequestId()).orElseThrow(TrustAnchorUnavailableException::new);
    }

    public Optional<TrustRootAnchorStatus> rootStatus(TrustSubject subject, UUID trackingId) {
        return db.sql("""
                SELECT r.request_id, r.state, r.transaction_hash, t.chain_id, r.block_number,
                    t.receipt_block_hash, t.confirmation_depth
                FROM trust_digest_anchor_request r LEFT JOIN trust_root_anchor_transaction t
                    ON r.request_id = t.request_id AND r.state = 'CONFIRMED'
                WHERE r.request_id = :request AND r.owner_account_id = :owner AND r.tenant_id = :tenant
                    AND r.subject_type = 'MERKLE_ROOT'
                """).param("request", trackingId).param("owner", subject.accountId())
                .param("tenant", subject.tenantId()).query((rs, row) -> new TrustRootAnchorStatus(
                        rs.getObject("request_id", UUID.class), TrustDigestAnchorState.valueOf(rs.getString("state")),
                        rs.getString("transaction_hash"), rs.getObject("chain_id", Long.class),
                        rs.getObject("block_number", Long.class), rs.getString("receipt_block_hash"),
                        rs.getObject("confirmation_depth", Integer.class))).optional();
    }

    private Claim claim(
            TrustSubject subject,
            String subjectType,
            UUID subjectId,
            long subjectVersion,
            String digestSha256,
            String keyHash) {
        try {
            return Objects.requireNonNull(transaction.execute(status -> {
                TrustDigestAnchorRequest existing = repository
                        .findByOwnerAccountIdAndTenantIdAndSubjectTypeAndSubjectIdAndSubjectVersionAndIdempotencyKeyHash(
                                subject.accountId(), subject.tenantId(), subjectType, subjectId, subjectVersion, keyHash)
                        .orElse(null);
                if (existing == null) {
                    existing = new TrustDigestAnchorRequest(
                            subject.accountId(), subject.tenantId(), subjectType, subjectId, subjectVersion,
                            digestSha256, keyHash, clock.instant());
                    repository.saveAndFlush(existing);
                    return new Claim(existing, true);
                } else if (!existing.matches(digestSha256, subjectVersion)) {
                    throw new TrustAnchorIdempotencyConflictException();
                }
                if (existing.getState() == TrustDigestAnchorState.CONFIRMED
                        || existing.getState() == TrustDigestAnchorState.SUBMITTING) {
                    return new Claim(existing, false);
                }
                if (existing.getState() != TrustDigestAnchorState.CONFIRMED
                        && existing.getState() != TrustDigestAnchorState.SUBMITTING) {
                    existing.claim(clock.instant());
                    repository.saveAndFlush(existing);
                }
                return new Claim(existing, true);
            }));
        } catch (TrustAnchorIdempotencyConflictException exception) {
            throw exception;
        } catch (DataIntegrityViolationException exception) {
            // A concurrent first request can win the unique reservation after our
            // initial lookup. Re-read in a fresh transaction so the losing caller
            // converges to the durable winner instead of returning a spurious 503.
            return recoverAfterReservationCollision(
                    subject, subjectType, subjectId, subjectVersion, digestSha256, keyHash, exception);
        } catch (DataAccessException | TransactionTimedOutException exception) {
            throw new TrustAnchorUnavailableException(exception);
        }
    }

    private Claim recoverAfterReservationCollision(
            TrustSubject subject,
            String subjectType,
            UUID subjectId,
            long subjectVersion,
            String digestSha256,
            String keyHash,
            DataIntegrityViolationException collision) {
        try {
            return Objects.requireNonNull(transaction.execute(status -> {
                TrustDigestAnchorRequest existing = repository
                        .findByOwnerAccountIdAndTenantIdAndSubjectTypeAndSubjectIdAndSubjectVersionAndIdempotencyKeyHash(
                                subject.accountId(), subject.tenantId(), subjectType, subjectId, subjectVersion, keyHash)
                        .orElseThrow(() -> new TrustAnchorUnavailableException(collision));
                if (!existing.matches(digestSha256, subjectVersion)) {
                    throw new TrustAnchorIdempotencyConflictException();
                }
                return new Claim(existing, false);
            }));
        } catch (TrustAnchorIdempotencyConflictException exception) {
            throw exception;
        } catch (TrustAnchorUnavailableException exception) {
            throw exception;
        } catch (DataAccessException | TransactionTimedOutException exception) {
            throw new TrustAnchorUnavailableException(exception);
        }
    }

    private record Claim(TrustDigestAnchorRequest request, boolean shouldSubmit) {}

    private TrustDigestAnchorResult complete(TrustSubject subject, UUID requestId, TrustAnchorClient.AnchorResult result) {
        if (result == null || result.transactionHash() == null || result.transactionHash().isBlank()) {
            throw new TrustAnchorUnavailableException();
        }
        return Objects.requireNonNull(transaction.execute(status -> {
            TrustDigestAnchorRequest request = repository
                    .findByRequestIdAndOwnerAccountIdAndTenantId(requestId, subject.accountId(), subject.tenantId())
                    .orElseThrow(TrustAnchorUnavailableException::new);
            request.markConfirmed(result.transactionHash(), result.blockNumber(), clock.instant());
            repository.saveAndFlush(request);
            return TrustDigestAnchorResult.from(request);
        }));
    }

    private void reset(TrustSubject subject, UUID requestId, String failureCode) {
        try {
            transaction.executeWithoutResult(status -> repository
                    .findByRequestIdAndOwnerAccountIdAndTenantId(requestId, subject.accountId(), subject.tenantId())
                    .ifPresent(request -> {
                        request.resetPending(failureCode, clock.instant());
                        repository.saveAndFlush(request);
                    }));
        } catch (DataAccessException | TransactionTimedOutException ignored) {
            // The original provider classification remains the safe response; reconciliation retries by key.
        }
    }

    private static void validateDigest(String digest) {
        if (digest == null || !digest.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("digestSha256 must be a SHA-256 digest");
        }
    }

    private static String requireKey(String value) {
        if (value == null || !value.matches("[A-Za-z0-9._~-]{1,128}")) {
            throw new IllegalArgumentException("Idempotency-Key must be 1-128 ASCII-safe characters");
        }
        return value;
    }

    private static String hashKey(String key) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(key.getBytes(StandardCharsets.US_ASCII)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }
}
