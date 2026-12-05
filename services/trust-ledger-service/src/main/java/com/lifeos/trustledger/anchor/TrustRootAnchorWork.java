package com.lifeos.trustledger.anchor;

import static com.lifeos.trustledger.anchor.TrustDigestAnchorState.CONFIRMED;
import static com.lifeos.trustledger.anchor.TrustDigestAnchorState.FAILED;
import static com.lifeos.trustledger.anchor.TrustDigestAnchorState.INDETERMINATE;
import static com.lifeos.trustledger.anchor.TrustDigestAnchorState.PENDING;

import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** The durable scheduler uses the existing digest request as its queue and source of status. */
@Component
class TrustRootAnchorWork {

    static final int MAX_FAILURE_ATTEMPTS = 20;
    private static final int CONFIRMATION_POLL_SECONDS = 5;
    private final JdbcClient db;
    private final MeterRegistry metrics;

    TrustRootAnchorWork(JdbcClient db, MeterRegistry metrics) {
        this.db = db;
        this.metrics = metrics;
    }

    @Transactional(timeout = 5)
    public Optional<Claim> claim(Account account) {
        db.sql("""
                INSERT INTO trust_root_anchor_signer (chain_id, address) VALUES (:chain, :address)
                ON CONFLICT DO NOTHING
                """).param("chain", account.chainId()).param("address", account.address()).update();
        return db.sql("""
                SELECT active_request_id, minimum_nonce FROM trust_root_anchor_signer
                WHERE chain_id = :chain AND address = :address FOR UPDATE SKIP LOCKED
                """).param("chain", account.chainId()).param("address", account.address())
                .query((rs, row) -> new Signer(
                        rs.getObject("active_request_id", UUID.class),
                        rs.getBigDecimal("minimum_nonce").toBigIntegerExact()))
                .optional().flatMap(signer -> claimRequest(account, signer));
    }

    private Optional<Claim> claimRequest(Account account, Signer signer) {
        UUID lease = UUID.randomUUID();
        String selection = signer.activeRequest() != null ? " AND r.request_id = :active " : """
                 AND NOT EXISTS (SELECT 1 FROM trust_root_anchor_signer s WHERE s.active_request_id = r.request_id)
                """;
        var query = db.sql("""
                SELECT r.request_id, r.digest_sha256, r.created_at, r.root_traceparent, r.root_attempts,
                    r.transaction_hash
                FROM trust_digest_anchor_request r
                WHERE r.root_due_at <= CURRENT_TIMESTAMP
                  AND (r.root_lease_until IS NULL OR r.root_lease_until <= CURRENT_TIMESTAMP)
                """ + selection + " ORDER BY r.root_due_at, r.request_id LIMIT 1 FOR UPDATE SKIP LOCKED");
        if (signer.activeRequest() != null) {
            query.param("active", signer.activeRequest());
        }
        var claim = query.query((rs, row) -> new Claim(rs.getObject("request_id", UUID.class),
                rs.getString("digest_sha256"), lease, account, signer.minimumNonce(),
                rs.getInt("root_attempts") + 1, rs.getString("transaction_hash"),
                rs.getObject("created_at", OffsetDateTime.class), rs.getString("root_traceparent"))).optional();
        claim.ifPresent(found -> {
            db.sql("""
                    UPDATE trust_root_anchor_signer SET active_request_id = :request
                    WHERE chain_id = :chain AND address = :address
                    """).param("request", found.id()).param("chain", account.chainId())
                    .param("address", account.address()).update();
            db.sql("""
                    UPDATE trust_digest_anchor_request SET root_attempts = :attempts, root_lease_token = :lease,
                        root_lease_until = CURRENT_TIMESTAMP + INTERVAL '5' MINUTE
                    WHERE request_id = :request
                    """).param("attempts", found.attempt()).param("lease", lease).param("request", found.id()).update();
        });
        return claim;
    }

    Optional<Prepared> prepared(Claim claim) {
        return db.sql("""
                SELECT chain_id, signer, contract_address, nonce, signed_bytes,
                    confirmation_depth, receipt_block, receipt_block_hash
                FROM trust_root_anchor_transaction WHERE request_id = :request
                """).param("request", claim.id()).query((rs, row) -> {
                    Long block = rs.getObject("receipt_block", Long.class);
                    Evidence evidence = block == null ? null : new Evidence(block, rs.getString("receipt_block_hash"));
                    return new Prepared(new Account(rs.getLong("chain_id"), rs.getString("signer")),
                            rs.getString("contract_address"), rs.getBigDecimal("nonce").toBigIntegerExact(),
                            rs.getBytes("signed_bytes"), claim.hash(), rs.getInt("confirmation_depth"), evidence);
                }).optional();
    }

    /** Commits the transaction identity and broadcast intent before the worker can perform network I/O. */
    @Transactional(timeout = 5)
    public boolean recordIntent(Claim claim, Prepared transaction) {
        if (!lockLease(claim)) {
            return false;
        }
        db.sql("""
                INSERT INTO trust_root_anchor_transaction
                    (request_id, chain_id, signer, contract_address, nonce, signed_bytes, confirmation_depth)
                VALUES (:request, :chain, :address, :contract, :nonce, :bytes, :depth)
                """).param("request", claim.id()).param("chain", transaction.account().chainId())
                .param("address", transaction.account().address()).param("contract", transaction.contract())
                .param("nonce", new BigDecimal(transaction.nonce())).param("bytes", transaction.bytes())
                .param("depth", transaction.depth()).update();
        db.sql("""
                UPDATE trust_digest_anchor_request SET state = 'SUBMITTED', transaction_hash = :hash,
                    updated_at = CURRENT_TIMESTAMP WHERE request_id = :request
                """).param("hash", transaction.hash()).param("request", claim.id()).update();
        return true;
    }

    @Transactional(timeout = 5)
    public void finish(Claim claim, Prepared transaction, Result result) {
        // Lock in the same order as claim(), including when a stale worker tries to finish.
        db.sql("""
                SELECT address FROM trust_root_anchor_signer
                WHERE chain_id = :chain AND address = :address FOR UPDATE
                """).param("chain", claim.account().chainId()).param("address", claim.account().address())
                .query(String.class).single();
        if (!lockLease(claim)) {
            return;
        }

        Evidence evidence = result.evidence();
        if (evidence != null) {
            db.sql("""
                    UPDATE trust_root_anchor_transaction SET receipt_block = :block, receipt_block_hash = :blockHash,
                        receipt_observed_at = CURRENT_TIMESTAMP
                    WHERE request_id = :request AND receipt_observed_at IS NULL
                    """).param("request", claim.id()).param("block", evidence.block())
                    .param("blockHash", evidence.blockHash()).update();
        }

        boolean waitingForDepth = result.waitingForDepth();
        boolean confirmationExpired = waitingForDepth && confirmationWindowElapsed(claim.id());
        boolean retriesExhausted = !waitingForDepth && !result.terminal() && claim.attempt() >= MAX_FAILURE_ATTEMPTS;
        boolean terminal = result.terminal() || retriesExhausted || confirmationExpired;
        TrustDigestAnchorState state = result.state();
        String failure = result.failure();
        if (retriesExhausted || confirmationExpired) {
            state = transaction == null ? FAILED : INDETERMINATE;
            failure = confirmationExpired ? "CONFIRMATION_WAIT_EXHAUSTED" : "RETRY_EXHAUSTED";
        }
        // Charge the attempt at claim time so an expired lease counts. A healthy shallow
        // receipt refunds it and follows the separate, durable confirmation window.
        int attempts = waitingForDepth ? claim.attempt() - 1 : claim.attempt();
        int delay = waitingForDepth ? CONFIRMATION_POLL_SECONDS : retryDelay(claim.attempt());
        db.sql("""
                UPDATE trust_digest_anchor_request SET state = :state, block_number = :block,
                    last_failure_code = :failure, updated_at = CURRENT_TIMESTAMP, root_lease_token = NULL,
                    root_attempts = :attempts, root_lease_until = NULL, root_due_at = CASE WHEN :terminal THEN NULL
                        ELSE CURRENT_TIMESTAMP + CAST(:delay AS INTEGER) * INTERVAL '1' SECOND END
                WHERE request_id = :request
                """).param("state", state.name()).param("block", state == CONFIRMED ? evidence.block() : null)
                .param("failure", failure).param("terminal", terminal).param("attempts", attempts)
                .param("delay", delay).param("request", claim.id()).update();

        if (result.nonceDisposition() != NonceDisposition.UNRESOLVED) {
            db.sql("UPDATE trust_root_anchor_transaction SET signed_bytes = NULL WHERE request_id = :request")
                    .param("request", claim.id()).update();
            BigInteger nextNonce = result.nonceDisposition() == NonceDisposition.CONSUMED
                    ? transaction.nonce().add(BigInteger.ONE) : transaction.nonce();
            releaseSigner(claim, nextNonce);
        } else if (transaction == null && terminal) {
            releaseSigner(claim, claim.minimumNonce());
        }

        metrics.counter("trust.root.anchor.state", "state", state.name()).increment();
        if (retriesExhausted || confirmationExpired) {
            metrics.counter("trust.root.anchor.exhausted", "stage", confirmationExpired ? "confirmation" : "chain")
                    .increment();
        }
        if (state == CONFIRMED) {
            metrics.timer("trust.root.anchor.confirmation").record(Duration.between(claim.createdAt(), OffsetDateTime.now()));
        }
    }

    private boolean confirmationWindowElapsed(UUID requestId) {
        return db.sql("""
                SELECT receipt_observed_at <= CURRENT_TIMESTAMP - INTERVAL '1' HOUR
                FROM trust_root_anchor_transaction WHERE request_id = :request
                """).param("request", requestId).query(Boolean.class).single();
    }

    private boolean lockLease(Claim claim) {
        return db.sql("""
                SELECT request_id FROM trust_digest_anchor_request
                WHERE request_id = :request AND root_lease_token = :lease AND root_lease_until > CURRENT_TIMESTAMP
                FOR UPDATE
                """).param("request", claim.id()).param("lease", claim.lease()).query(UUID.class).optional().isPresent();
    }

    private void releaseSigner(Claim claim, BigInteger floor) {
        db.sql("""
                UPDATE trust_root_anchor_signer SET active_request_id = NULL, minimum_nonce = :floor
                WHERE chain_id = :chain AND address = :address AND active_request_id = :request
                """).param("floor", new BigDecimal(floor)).param("chain", claim.account().chainId())
                .param("address", claim.account().address()).param("request", claim.id()).update();
    }

    static int retryDelay(int attempt) {
        return ThreadLocalRandom.current().nextInt(1, (1 << Math.min(attempt, 6)) + 1);
    }

    record Account(long chainId, String address) {}

    private record Signer(UUID activeRequest, BigInteger minimumNonce) {}

    record Claim(UUID id, String root, UUID lease, Account account, BigInteger minimumNonce, int attempt,
                 String hash, OffsetDateTime createdAt, String traceparent) {}

    record Prepared(Account account, String contract, BigInteger nonce, byte[] bytes, String hash, int depth,
                    Evidence receipt) {

        @Override
        public String toString() {
            return "Prepared root anchor transaction";
        }
    }

    record Evidence(long block, String blockHash) {}

    enum NonceDisposition { UNRESOLVED, REUSABLE, CONSUMED }

    record Result(TrustDigestAnchorState state, String failure, Evidence evidence,
                  NonceDisposition nonceDisposition) {

        boolean waitingForDepth() {
            return state == TrustDigestAnchorState.SUBMITTED && evidence != null;
        }

        static Result prepareUnavailable() {
            return new Result(PENDING, "PREPARE_UNAVAILABLE", null, NonceDisposition.UNRESOLVED);
        }

        static Result uncertain(String failure) {
            return new Result(INDETERMINATE, failure, null, NonceDisposition.UNRESOLVED);
        }

        boolean terminal() {
            return state == CONFIRMED || state == FAILED;
        }
    }
}
