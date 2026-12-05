package com.lifeos.trustledger.anchor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.lifeos.trustledger.access.TrustSubject;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;

@SpringBootTest
class TrustRootAnchorReservationIntegrationTest {

    private static final String ROOT = "a".repeat(64);

    @Autowired
    private TrustDigestAnchorService service;

    @Autowired
    private JdbcClient db;

    @Test
    void reservesOneRequestAndOutboxRowAndScopesStatusToTheOwner() {
        var owner = subject();
        var created = service.requestRoot(owner, ROOT, "root-key");

        assertThat(created.state()).isEqualTo(TrustDigestAnchorState.PENDING);
        assertThat(service.requestRoot(owner, ROOT, "root-key")).isEqualTo(created);
        assertThatThrownBy(() -> service.requestRoot(owner, "b".repeat(64), "root-key"))
                .isInstanceOf(TrustAnchorIdempotencyConflictException.class);
        assertThat(service.rootStatus(owner, created.trackingId())).contains(created);
        assertThat(service.rootStatus(subject(), created.trackingId())).isEmpty();
        assertThat(db.sql("SELECT count(*) FROM trust_root_anchor_outbox WHERE request_id = :request")
                .param("request", created.trackingId()).query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void rejectsZeroNonCanonicalAndUnboundedInput() {
        var owner = subject();
        assertThatThrownBy(() -> service.requestRoot(owner, "0".repeat(64), "key"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.requestRoot(owner, ROOT.toUpperCase(java.util.Locale.ROOT), "key"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.requestRoot(owner, ROOT, "x".repeat(129)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static TrustSubject subject() {
        return new TrustSubject(UUID.randomUUID(), UUID.randomUUID(), "password", ROOT);
    }
}
