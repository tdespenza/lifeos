package com.lifeos.trustledger.anchor;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Durable publication leases. The request is also the consumer inbox. */
@Component
class TrustRootAnchorOutbox {

    static final int MAX_ATTEMPTS = 8;
    private final JdbcClient db;

    TrustRootAnchorOutbox(JdbcClient db) {
        this.db = db;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueue(UUID requestId, String traceparent) {
        db.sql("""
                UPDATE trust_digest_anchor_request
                SET root_due_at = CURRENT_TIMESTAMP + INTERVAL '5' SECOND, root_traceparent = :traceparent
                WHERE request_id = :request
                """).param("traceparent", traceparent).param("request", requestId).update();
        db.sql("""
                INSERT INTO trust_root_anchor_outbox (event_id, request_id, created_at, due_at)
                VALUES (:event, :request, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """).param("event", UUID.randomUUID()).param("request", requestId).update();
    }

    @Transactional(timeout = 5)
    public Optional<Event> claim() {
        UUID lease = UUID.randomUUID();
        var event = db.sql("""
                SELECT o.event_id, o.request_id, o.attempts, o.created_at,
                    (SELECT r.root_traceparent FROM trust_digest_anchor_request r WHERE r.request_id = o.request_id)
                        AS root_traceparent
                FROM trust_root_anchor_outbox o
                WHERE o.published_at IS NULL AND o.dead_at IS NULL AND o.due_at <= CURRENT_TIMESTAMP
                  AND (o.lease_until IS NULL OR o.lease_until <= CURRENT_TIMESTAMP)
                ORDER BY o.due_at, o.event_id
                LIMIT 1 FOR UPDATE SKIP LOCKED
                """).query((rs, row) -> new Event(
                        rs.getObject("event_id", UUID.class), rs.getObject("request_id", UUID.class), lease,
                        rs.getInt("attempts") + 1, rs.getObject("created_at", OffsetDateTime.class),
                        rs.getString("root_traceparent"))).optional();
        event.ifPresent(claimed -> db.sql("""
                UPDATE trust_root_anchor_outbox SET attempts = :attempts, lease_token = :lease,
                    lease_until = CURRENT_TIMESTAMP + INTERVAL '30' SECOND
                WHERE event_id = :event
                """).param("attempts", claimed.attempt()).param("lease", lease)
                .param("event", claimed.id()).update());
        return event;
    }

    public boolean finish(Event event, boolean published) {
        // The failed row is itself the dead letter. Retain it for inspection and operator replay.
        return db.sql("""
                UPDATE trust_root_anchor_outbox SET lease_token = NULL, lease_until = NULL,
                    published_at = CASE WHEN :published THEN CURRENT_TIMESTAMP ELSE NULL END,
                    dead_at = CASE WHEN :dead THEN CURRENT_TIMESTAMP ELSE NULL END,
                    due_at = CURRENT_TIMESTAMP + CAST(:delay AS INTEGER) * INTERVAL '1' SECOND
                WHERE event_id = :event AND lease_token = :lease AND lease_until > CURRENT_TIMESTAMP
                """).param("published", published).param("dead", !published && event.attempt() >= MAX_ATTEMPTS)
                .param("delay", TrustRootAnchorWork.retryDelay(event.attempt()))
                .param("event", event.id()).param("lease", event.lease()).update() == 1;
    }

    public void prune() {
        db.sql("""
                DELETE FROM trust_root_anchor_outbox WHERE event_id IN (
                    SELECT event_id FROM trust_root_anchor_outbox
                    WHERE published_at < CURRENT_TIMESTAMP - INTERVAL '7' DAY
                    ORDER BY published_at, event_id LIMIT 100 FOR UPDATE SKIP LOCKED
                )
                """).update();
    }

    /** Acknowledgement follows commit. A redelivery cannot reset retries or re-open a terminal request. */
    @Transactional(timeout = 5)
    public void receive(UUID eventId, UUID requestId) {
        db.sql("""
                UPDATE trust_digest_anchor_request AS r SET root_event_id = :event,
                    root_due_at = CASE WHEN root_attempts = 0 AND root_lease_token IS NULL
                        THEN LEAST(root_due_at, CURRENT_TIMESTAMP) ELSE root_due_at END
                WHERE r.request_id = :request AND r.root_event_id IS NULL
                  AND r.subject_type = 'MERKLE_ROOT' AND r.root_due_at IS NOT NULL
                  AND EXISTS (SELECT 1 FROM trust_root_anchor_outbox o
                    WHERE o.event_id = :event AND o.request_id = r.request_id)
                """).param("event", eventId).param("request", requestId).update();
    }

    record Event(UUID id, UUID requestId, UUID lease, int attempt, OffsetDateTime createdAt, String traceparent) {}
}
