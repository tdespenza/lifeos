package com.lifeos.trustledger.anchor;

import static com.lifeos.trustledger.anchor.RootAnchorRpcFixture.includedReceipt;
import static com.lifeos.trustledger.anchor.RootAnchorRpcFixture.reply;
import static com.lifeos.trustledger.anchor.TrustDigestAnchorState.CONFIRMED;
import static com.lifeos.trustledger.anchor.TrustDigestAnchorState.FAILED;
import static com.lifeos.trustledger.anchor.TrustDigestAnchorState.INDETERMINATE;
import static com.lifeos.trustledger.anchor.TrustDigestAnchorState.SUBMITTED;
import static com.lifeos.trustledger.anchor.TrustRootAnchorWork.MAX_FAILURE_ATTEMPTS;
import static com.lifeos.trustledger.anchor.TrustRootAnchorWork.NonceDisposition.REUSABLE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.lifeos.trustledger.access.TrustSubject;
import com.lifeos.trustledger.anchor.TrustRootAnchorWork.Account;
import com.lifeos.trustledger.anchor.TrustRootAnchorWork.Evidence;
import com.lifeos.trustledger.anchor.TrustRootAnchorWork.Prepared;
import com.lifeos.trustledger.anchor.TrustRootAnchorWork.Result;
import com.lifeos.trustledger.anchor.Web3jBesuTrustAnchorClient.RootTransactions;
import com.lifeos.trustledger.config.BesuAnchorProperties;
import com.lifeos.trustledger.config.RootAnchorProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import java.io.IOException;
import java.math.BigInteger;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.web3j.crypto.Hash;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.DefaultBlockParameterName;
import org.web3j.protocol.core.Response;
import org.web3j.protocol.core.methods.response.EthBlockNumber;
import org.web3j.protocol.core.methods.response.EthCall;
import org.web3j.protocol.core.methods.response.EthChainId;
import org.web3j.protocol.core.methods.response.EthGetCode;
import org.web3j.protocol.core.methods.response.EthGetTransactionCount;
import org.web3j.protocol.core.methods.response.EthGetTransactionReceipt;
import org.web3j.protocol.core.methods.response.EthSendTransaction;
import org.web3j.protocol.core.methods.response.EthTransaction;
import org.web3j.utils.Numeric;

@SpringBootTest(properties = "spring.datasource.url="
        + "jdbc:h2:mem:root_anchor_work;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE")
class TrustRootAnchorWorkIntegrationTest {

    private static final String ROOT = "d".repeat(64);
    private static final String CONTRACT = "0x" + "b".repeat(40);
    private static final long NONCE = 2;
    private static final Account SIGNER = new Account(1337, "0x" + "a".repeat(40));

    @Autowired
    private TrustDigestAnchorService anchors;

    @Autowired
    private TrustRootAnchorWork work;

    @Autowired
    private TrustRootAnchorOutbox outbox;

    @Autowired
    private JdbcClient db;

    @BeforeEach
    void clearScratchQueue() {
        db.sql("DELETE FROM trust_root_anchor_outbox").update();
        db.sql("DELETE FROM trust_root_anchor_transaction").update();
        db.sql("DELETE FROM trust_root_anchor_signer").update();
        db.sql("DELETE FROM trust_digest_anchor_request").update();
    }

    @Test
    void expiredWorkerCannotFinishAndRecoveryKeepsSignedIdentityAndBlocksTheSignerOnExhaustion() {
        var owner = owner();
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
                    root_due_at = CURRENT_TIMESTAMP, root_attempts = :prior WHERE request_id = :id
                """).param("prior", MAX_FAILURE_ATTEMPTS - 1).param("id", first).update();
        var recovered = work.claim(SIGNER).orElseThrow();
        assertThat(recovered.lease()).isNotEqualTo(original.lease());
        var persisted = work.prepared(recovered).orElseThrow();
        assertThat(persisted.bytes()).containsExactly(signed);
        assertThat(persisted.hash()).isEqualTo(prepared.hash());
        assertThat(persisted.nonce()).isEqualTo(prepared.nonce());

        work.finish(original, prepared, new Result(FAILED, "TRANSACTION_REJECTED", null, REUSABLE));
        assertThat(anchors.rootStatus(owner, first)).get().extracting(TrustRootAnchorStatus::state).isEqualTo(SUBMITTED);

        work.finish(recovered, persisted, Result.uncertain("RPC_UNAVAILABLE"));
        assertThat(anchors.rootStatus(owner, first)).get()
                .extracting(TrustRootAnchorStatus::state).isEqualTo(INDETERMINATE);
        assertThat(work.prepared(recovered).orElseThrow().bytes()).containsExactly(signed);
        assertTerminal(first, "RETRY_EXHAUSTED");

        UUID second = anchors.requestRoot(owner, ROOT, "second").trackingId();
        outbox.receive(outbox.claim().orElseThrow().id(), second);
        assertThat(work.claim(SIGNER)).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"-32003, Intrinsic gas exceeds gas limit", "-32000, Transaction fee cap exceeded"})
    void definitiveBesuRejectionPersistsFailedForTheOwnerAndTheNextRequestClaimsTheNonce(int code, String message)
            throws IOException {
        var owner = owner();
        UUID rejected = anchors.requestRoot(owner, ROOT, "rejected").trackingId();
        UUID next = anchors.requestRoot(owner, ROOT, "next").trackingId();
        var rpc = mock(Web3j.class);
        var client = client(rpc, 3);
        reject(rpc, code, message);

        due(rejected);
        poller(client).scan();

        var status = anchors.rootStatus(owner, rejected).orElseThrow();
        assertThat(status.state()).isEqualTo(FAILED);
        assertThat(status.transactionHash()).startsWith("0x");
        assertTerminal(rejected, "TRANSACTION_REJECTED");
        assertThat(db.sql("SELECT signed_bytes IS NULL FROM trust_root_anchor_transaction WHERE request_id = :id")
                .param("id", rejected).query(Boolean.class).single()).isTrue();
        verify(rpc).ethSendRawTransaction(any());

        due(next);
        var claimed = work.claim(client.account()).orElseThrow();
        assertThat(claimed.id()).isEqualTo(next);
        assertThat(claimed.minimumNonce()).isEqualTo(BigInteger.valueOf(NONCE));
    }

    @ParameterizedTest
    @CsvSource({"2, 3, 1337", "3, 2, 1337", "2, 2, 1338"})
    void definitiveRejectionWithUnresolvedNonceRetainsSignerAndSignedBytes(
            long latestAfterSend, long pendingAfterSend, long chainAfterSend) throws IOException {
        var owner = owner();
        UUID rejected = anchors.requestRoot(owner, ROOT, "rejected").trackingId();
        UUID next = anchors.requestRoot(owner, ROOT, "next").trackingId();
        var rpc = mock(Web3j.class);
        var client = client(rpc, 3);
        reject(rpc, -32000, "Transaction fee cap exceeded");
        doReturn(reply(nonce(NONCE)), reply(nonce(latestAfterSend)))
                .when(rpc).ethGetTransactionCount(client.account().address(), DefaultBlockParameterName.LATEST);
        doReturn(reply(nonce(NONCE)), reply(nonce(pendingAfterSend)))
                .when(rpc).ethGetTransactionCount(client.account().address(), DefaultBlockParameterName.PENDING);
        doReturn(reply(chainId(1337)), reply(chainId(chainAfterSend))).when(rpc).ethChainId();

        due(rejected);
        poller(client).scan();

        assertThat(anchors.rootStatus(owner, rejected).orElseThrow().state()).isEqualTo(FAILED);
        assertTerminal(rejected, "TRANSACTION_REJECTED");
        assertSignerReserved(rpc, client.account(), owner, rejected, next);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shallowCanonicalReceiptsHaveAnIndependentBoundedConfirmationWindow(boolean expire) throws IOException {
        int depth = 128;
        var owner = owner();
        UUID id = anchors.requestRoot(owner, ROOT, "deep").trackingId();
        var rpc = mock(Web3j.class);
        var client = client(rpc, depth);
        var worker = poller(client);
        var tx = submit(rpc, client, worker, owner, id, depth);
        var canonical = new Evidence(10, "0x" + "c".repeat(64));
        includedReceipt(rpc, tx, ROOT, canonical, "0x1", canonical.blockHash());
        var head = tip(rpc, canonical.block());
        rootAlreadyAnchored(rpc);

        db.sql("UPDATE trust_digest_anchor_request SET root_attempts = :attempts WHERE request_id = :id")
                .param("attempts", MAX_FAILURE_ATTEMPTS - 1).param("id", id).update();
        for (int poll = 0; poll <= MAX_FAILURE_ATTEMPTS; poll++) {
            head.setResult("0x" + Long.toHexString(canonical.block() + poll));
            due(id);
            worker.scan();
            assertThat(anchors.rootStatus(owner, id).orElseThrow().state()).isEqualTo(SUBMITTED);
        }

        assertThat(db.sql("SELECT root_attempts FROM trust_digest_anchor_request WHERE request_id = :id")
                .param("id", id).query(Integer.class).single()).isEqualTo(MAX_FAILURE_ATTEMPTS - 1);

        db.sql("""
                UPDATE trust_root_anchor_transaction
                SET receipt_observed_at = CURRENT_TIMESTAMP - CAST(:minutes AS INTEGER) * INTERVAL '1' MINUTE
                WHERE request_id = :id
                """).param("minutes", expire ? 61 : 59).param("id", id).update();
        long confirmationBlock = canonical.block() + depth - 1L;
        head.setResult(quantity(confirmationBlock - 1));
        due(id);
        worker.scan();
        if (expire) {
            assertThat(anchors.rootStatus(owner, id).orElseThrow().state()).isEqualTo(INDETERMINATE);
            assertTerminal(id, "CONFIRMATION_WAIT_EXHAUSTED");
            UUID next = anchors.requestRoot(owner, ROOT, "after-expiry").trackingId();
            assertSignerReserved(rpc, client.account(), owner, id, next);
        } else {
            assertThat(anchors.rootStatus(owner, id).orElseThrow().state()).isEqualTo(SUBMITTED);
            head.setResult(quantity(confirmationBlock));
            due(id);
            worker.scan();
            assertConfirmed(owner, id, tx, canonical);
            verify(rpc).ethSendRawTransaction(any());
        }
    }

    @ParameterizedTest(name = "original receipt returns = {0}")
    @ValueSource(booleans = {true, false})
    void aMovedReceiptStaysIndeterminateAcrossWorkerScans(boolean recover) throws IOException {
        int depth = 3;
        var owner = owner();
        UUID id = anchors.requestRoot(owner, ROOT, "moved").trackingId();
        var rpc = mock(Web3j.class);
        var client = client(rpc, depth);
        var worker = poller(client);
        var tx = submit(rpc, client, worker, owner, id, depth);
        var original = new Evidence(10, "0x" + "c".repeat(64));
        includedReceipt(rpc, tx, ROOT, original, "0x1", original.blockHash());
        var head = tip(rpc, original.block());
        due(id);
        worker.scan();
        assertThat(anchors.rootStatus(owner, id).orElseThrow().state()).isEqualTo(SUBMITTED);

        var moved = new Evidence(11, "0x" + "e".repeat(64));
        includedReceipt(rpc, tx, ROOT, moved, "0x1", moved.blockHash());
        head.setResult(quantity(moved.block() + depth - 1L));
        rootAlreadyAnchored(rpc);
        if (!recover) {
            leaveTwoAttempts(id);
        }
        due(id);
        worker.scan();

        var status = anchors.rootStatus(owner, id).orElseThrow();
        assertThat(status.state()).isEqualTo(INDETERMINATE);
        assertThat(status.transactionHash()).isEqualTo(tx.hash());
        if (!recover) {
            assertRetryScheduled(id, "RECEIPT_CHANGED");
        }

        due(id);
        worker.scan();
        assertThat(anchors.rootStatus(owner, id).orElseThrow().state()).isEqualTo(INDETERMINATE);

        if (recover) {
            includedReceipt(rpc, tx, ROOT, original, "0x1", original.blockHash());
            head.setResult(quantity(original.block() + depth - 1L));
            due(id);
            worker.scan();
            assertConfirmed(owner, id, tx, original);
        } else {
            assertRetryExhausted(owner, id, tx.hash());
        }
        verify(rpc).ethSendRawTransaction(any());
    }

    @ParameterizedTest(name = "canonical receipt arrives = {0}")
    @ValueSource(booleans = {true, false})
    void knownTransactionReconcilesOnItsSchedule(boolean recover) throws IOException {
        int depth = 3;
        var owner = owner();
        UUID id = anchors.requestRoot(owner, ROOT, "known").trackingId();
        var rpc = mock(Web3j.class);
        var client = client(rpc, depth);
        var worker = poller(client);
        reject(rpc, -32000, "Known transaction");
        if (!recover) {
            leaveTwoAttempts(id);
        }
        due(id);
        worker.scan();

        var uncertain = anchors.rootStatus(owner, id).orElseThrow();
        assertThat(uncertain.state()).isEqualTo(INDETERMINATE);
        var tx = new Prepared(client.account(), CONTRACT, BigInteger.valueOf(NONCE), null,
                uncertain.transactionHash(), depth, null);
        var canonical = new Evidence(10, "0x" + "c".repeat(64));
        if (recover) {
            includedReceipt(rpc, tx, ROOT, canonical, "0x1", canonical.blockHash());
            tip(rpc, canonical.block() + depth - 1L);
            rootAlreadyAnchored(rpc);
        } else {
            assertRetryScheduled(id, "BROADCAST_UNCERTAIN");
            doReturn(reply(new EthGetTransactionReceipt())).when(rpc).ethGetTransactionReceipt(tx.hash());
            doReturn(reply(new EthTransaction())).when(rpc).ethGetTransactionByHash(tx.hash());
        }

        due(id);
        worker.scan();

        if (recover) {
            assertConfirmed(owner, id, tx, canonical);
            verify(rpc).ethSendRawTransaction(any());
        } else {
            assertRetryExhausted(owner, id, tx.hash());
            var submissions = ArgumentCaptor.forClass(String.class);
            verify(rpc, times(2)).ethSendRawTransaction(submissions.capture());
            assertThat(submissions.getAllValues().getFirst()).isEqualTo(submissions.getValue());
        }
    }

    @Test
    void finalOutboxFailureCannotBeClaimedEvenWhenItsDueTimePasses() {
        UUID request = anchors.requestRoot(owner(), ROOT, "dead-letter").trackingId();
        db.sql("""
                UPDATE trust_root_anchor_outbox SET attempts = :prior, due_at = CURRENT_TIMESTAMP
                WHERE request_id = :request
                """).param("prior", TrustRootAnchorOutbox.MAX_ATTEMPTS - 1).param("request", request).update();
        var last = outbox.claim().orElseThrow();
        assertThat(last.attempt()).isEqualTo(TrustRootAnchorOutbox.MAX_ATTEMPTS);
        assertThat(outbox.finish(last, false)).isTrue();

        db.sql("UPDATE trust_root_anchor_outbox SET due_at = CURRENT_TIMESTAMP WHERE event_id = :id")
                .param("id", last.id()).update();
        assertThat(outbox.claim()).isEmpty();
    }

    private void assertSignerReserved(Web3j rpc, Account account, TrustSubject owner, UUID id, UUID next) {
        due(next);
        assertThat(work.claim(account)).isEmpty();

        var submitted = ArgumentCaptor.forClass(String.class);
        verify(rpc).ethSendRawTransaction(submitted.capture());
        assertThat(anchors.rootStatus(owner, id).orElseThrow().transactionHash())
                .isEqualTo(Hash.sha3(submitted.getValue()));
        var retained = db.sql("SELECT signed_bytes FROM trust_root_anchor_transaction WHERE request_id = :id")
                .param("id", id).query((row, number) -> row.getBytes(1)).optional();
        assertThat(retained).hasValueSatisfying(bytes ->
                assertThat(bytes).containsExactly(Numeric.hexStringToByteArray(submitted.getValue())));
    }

    private void assertTerminal(UUID id, String reason) {
        assertThat(db.sql("""
                SELECT last_failure_code FROM trust_digest_anchor_request
                WHERE request_id = :id AND root_due_at IS NULL
                """).param("id", id).query(String.class).optional()).contains(reason);
    }

    private void leaveTwoAttempts(UUID id) {
        db.sql("UPDATE trust_digest_anchor_request SET root_attempts = :attempts WHERE request_id = :id")
                .param("attempts", MAX_FAILURE_ATTEMPTS - 2).param("id", id).update();
    }

    private void assertRetryScheduled(UUID id, String reason) {
        assertThat(db.sql("""
                SELECT last_failure_code FROM trust_digest_anchor_request
                WHERE request_id = :id AND root_due_at IS NOT NULL
                """).param("id", id).query(String.class).optional()).contains(reason);
    }

    private void assertRetryExhausted(TrustSubject owner, UUID id, String hash) {
        assertTerminal(id, "RETRY_EXHAUSTED");
        var status = anchors.rootStatus(owner, id).orElseThrow();
        assertThat(status.trackingId()).isEqualTo(id);
        assertThat(status.state()).isEqualTo(INDETERMINATE);
        assertThat(status.transactionHash()).isEqualTo(hash);
        assertThat(db.sql("SELECT root_attempts FROM trust_digest_anchor_request WHERE request_id = :id")
                .param("id", id).query(Integer.class).single()).isEqualTo(MAX_FAILURE_ATTEMPTS);
    }

    private void assertConfirmed(TrustSubject owner, UUID id, Prepared tx, Evidence canonical) {
        var status = anchors.rootStatus(owner, id).orElseThrow();
        assertThat(status.trackingId()).isEqualTo(id);
        assertThat(status.state()).isEqualTo(CONFIRMED);
        assertThat(status.transactionHash()).isEqualTo(tx.hash());
        assertThat(status.blockHash()).isEqualTo(canonical.blockHash());
        assertThat(status.confirmationDepth()).isEqualTo(tx.depth());
    }

    private void due(UUID id) {
        int updated = db.sql("""
                UPDATE trust_digest_anchor_request SET root_due_at = CURRENT_TIMESTAMP
                WHERE request_id = :id AND root_due_at IS NOT NULL
                """).param("id", id).update();
        assertThat(updated).as("Existing scan scheduled for %s", id).isOne();
    }

    private TrustRootAnchorWorker.ChainPoller poller(RootTransactions client) {
        var worker = new TrustRootAnchorWorker(work, new TrustRootAnchorTrace(ObservationRegistry.NOOP));
        return worker.new ChainPoller(client);
    }

    private Prepared submit(Web3j rpc, RootTransactions client, TrustRootAnchorWorker.ChainPoller worker,
                            TrustSubject owner, UUID id, int depth) throws IOException {
        doAnswer(invocation -> {
            var response = new EthSendTransaction();
            response.setResult(Hash.sha3(invocation.getArgument(0, String.class)));
            return reply(response);
        }).when(rpc).ethSendRawTransaction(any());
        due(id);
        worker.scan();
        var status = anchors.rootStatus(owner, id).orElseThrow();
        assertThat(status.state()).isEqualTo(SUBMITTED);
        return new Prepared(client.account(), CONTRACT, BigInteger.valueOf(NONCE), null,
                status.transactionHash(), depth, null);
    }

    private static void reject(Web3j rpc, int code, String message) throws IOException {
        var response = new EthSendTransaction();
        response.setError(new Response.Error(code, message));
        doReturn(reply(response)).when(rpc).ethSendRawTransaction(any());
    }

    private static EthBlockNumber tip(Web3j rpc, long block) throws IOException {
        var head = new EthBlockNumber();
        head.setResult(quantity(block));
        doReturn(reply(head)).when(rpc).ethBlockNumber();
        return head;
    }

    private static void rootAlreadyAnchored(Web3j rpc) throws IOException {
        var anchored = new EthCall();
        anchored.setResult("0x" + "0".repeat(63) + "1");
        doReturn(reply(anchored)).when(rpc).ethCall(any(), any());
    }

    private static EthChainId chainId(long value) {
        var response = new EthChainId();
        response.setResult(quantity(value));
        return response;
    }

    private static EthGetTransactionCount nonce(long value) {
        var response = new EthGetTransactionCount();
        response.setResult(quantity(value));
        return response;
    }

    private static String quantity(long value) {
        return Numeric.encodeQuantity(BigInteger.valueOf(value));
    }

    private static RootTransactions client(Web3j rpc, int depth) throws IOException {
        doReturn(reply(chainId(1337))).when(rpc).ethChainId();
        doReturn(reply(nonce(NONCE))).when(rpc).ethGetTransactionCount(any(), any());
        var code = new EthGetCode();
        code.setResult("0x60");
        doReturn(reply(code)).when(rpc).ethGetCode(CONTRACT, DefaultBlockParameterName.LATEST);

        var besu = new BesuAnchorProperties();
        besu.setContractAddress(CONTRACT);
        var root = new RootAnchorProperties();
        root.setSignerPrivateKey("0".repeat(63) + "3");
        root.setConfirmationDepth(depth);
        return new RootTransactions(besu, root, ObservationRegistry.NOOP, new SimpleMeterRegistry(), rpc);
    }

    private static TrustSubject owner() {
        return new TrustSubject(UUID.randomUUID(), UUID.randomUUID(), "password", ROOT);
    }
}
