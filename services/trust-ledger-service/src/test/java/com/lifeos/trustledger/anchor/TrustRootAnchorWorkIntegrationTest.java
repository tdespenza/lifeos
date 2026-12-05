package com.lifeos.trustledger.anchor;

import static com.lifeos.trustledger.anchor.TrustDigestAnchorState.FAILED;
import static com.lifeos.trustledger.anchor.TrustDigestAnchorState.INDETERMINATE;
import static com.lifeos.trustledger.anchor.TrustDigestAnchorState.SUBMITTED;
import static org.assertj.core.api.Assertions.assertThat;

import com.lifeos.trustledger.access.TrustSubject;
import com.lifeos.trustledger.anchor.TrustRootAnchorWork.Account;
import com.lifeos.trustledger.anchor.TrustRootAnchorWork.Prepared;
import com.lifeos.trustledger.anchor.TrustRootAnchorWork.Result;
import java.math.BigInteger;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;

@SpringBootTest(properties = "spring.datasource.url="
        + "jdbc:h2:mem:root_anchor_work;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE")
class TrustRootAnchorWorkIntegrationTest {

    private static final String ROOT = "d".repeat(64);
    private static final Account SIGNER = new Account(1337, "0x" + "a".repeat(40));

    @Autowired
    private TrustDigestAnchorService anchors;

    @Autowired
    private TrustRootAnchorWork work;

    @Autowired
    private TrustRootAnchorOutbox outbox;

    @Autowired
    private JdbcClient db;

    @Test
    void expiredWorkerCannotFinishAndRecoveryKeepsSignedIdentityAndBlocksTheSignerOnExhaustion() {
        var owner = new TrustSubject(UUID.randomUUID(), UUID.randomUUID(), "password", ROOT);
        UUID first = anchors.requestRoot(owner, ROOT, "first").trackingId();

        var originalEvent = outbox.claim().orElseThrow();
        db.sql("""
                UPDATE trust_root_anchor_outbox SET lease_until = CURRENT_TIMESTAMP - INTERVAL '1' SECOND
                WHERE event_id = :id
                """).param("id", originalEvent.id()).update();
        var event = outbox.claim().orElseThrow();
        assertThat(event.id()).isEqualTo(originalEvent.id());
        assertThat(outbox.finish(originalEvent, true)).isFalse();
        outbox.receive(event.id(), first);
        outbox.receive(event.id(), first);
        assertThat(outbox.finish(event, true)).isTrue();

        var original = work.claim(SIGNER).orElseThrow();
        assertThat(original.id()).isEqualTo(first);
        assertThat(work.claim(SIGNER)).isEmpty();

        byte[] signed = {10, 20, 30};
        var prepared = new Prepared(SIGNER, "0x" + "b".repeat(40), BigInteger.TWO, signed,
                "0x" + "c".repeat(64), 3, null);
        assertThat(work.recordIntent(original, prepared)).isTrue();
        assertThat(anchors.rootStatus(owner, first)).get().extracting(TrustRootAnchorStatus::state).isEqualTo(SUBMITTED);

        // Crash immediately after the send intent commits. Kafka redelivery does not reopen the
        // lease, while the due-work scanner can recover an expired claim on the final attempt.
        db.sql("""
                UPDATE trust_digest_anchor_request SET root_lease_until = CURRENT_TIMESTAMP - INTERVAL '1' SECOND,
                    root_attempts = :prior WHERE request_id = :id
                """).param("prior", TrustRootAnchorWork.MAX_ATTEMPTS - 1).param("id", first).update();
        var recovered = work.claim(SIGNER).orElseThrow();
        assertThat(recovered.lease()).isNotEqualTo(original.lease());
        var persisted = work.prepared(recovered).orElseThrow();
        assertThat(persisted.bytes()).containsExactly(signed);
        assertThat(persisted.hash()).isEqualTo(prepared.hash());
        assertThat(persisted.nonce()).isEqualTo(prepared.nonce());

        work.finish(original, prepared, new Result(FAILED, "TRANSACTION_REJECTED", null, false));
        assertThat(anchors.rootStatus(owner, first)).get().extracting(TrustRootAnchorStatus::state).isEqualTo(SUBMITTED);

        work.finish(recovered, persisted, Result.uncertain("RPC_UNAVAILABLE"));
        assertThat(anchors.rootStatus(owner, first)).get()
                .extracting(TrustRootAnchorStatus::state).isEqualTo(INDETERMINATE);
        assertThat(work.prepared(recovered).orElseThrow().bytes()).containsExactly(signed);

        UUID second = anchors.requestRoot(owner, ROOT, "second").trackingId();
        outbox.receive(outbox.claim().orElseThrow().id(), second);
        assertThat(work.claim(SIGNER)).isEmpty();
    }
}
