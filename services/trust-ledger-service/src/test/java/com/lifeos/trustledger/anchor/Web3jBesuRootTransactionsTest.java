package com.lifeos.trustledger.anchor;

import static com.lifeos.trustledger.anchor.RootAnchorRpcFixture.includedReceipt;
import static com.lifeos.trustledger.anchor.RootAnchorRpcFixture.reply;
import static com.lifeos.trustledger.anchor.TrustDigestAnchorState.INDETERMINATE;
import static com.lifeos.trustledger.anchor.TrustRootAnchorWork.NonceDisposition.CONSUMED;
import static com.lifeos.trustledger.anchor.TrustRootAnchorWork.NonceDisposition.UNRESOLVED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.lifeos.trustledger.anchor.TrustRootAnchorWork.Evidence;
import com.lifeos.trustledger.anchor.TrustRootAnchorWork.Prepared;
import com.lifeos.trustledger.anchor.Web3jBesuTrustAnchorClient.RootTransactions;
import com.lifeos.trustledger.config.BesuAnchorProperties;
import com.lifeos.trustledger.config.RootAnchorProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import java.io.IOException;
import java.math.BigInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.web3j.crypto.Hash;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.Response;
import org.web3j.protocol.core.methods.response.EthBlockNumber;
import org.web3j.protocol.core.methods.response.EthCall;
import org.web3j.protocol.core.methods.response.EthChainId;
import org.web3j.protocol.core.methods.response.EthGetTransactionCount;
import org.web3j.protocol.core.methods.response.EthGetTransactionReceipt;
import org.web3j.protocol.core.methods.response.EthSendTransaction;
import org.web3j.protocol.core.methods.response.EthTransaction;
import org.web3j.utils.Numeric;

class Web3jBesuRootTransactionsTest {

    private static final String ROOT = "a".repeat(64);
    private static final String CONTRACT = "0x" + "1".repeat(40);
    private static final String BLOCK_HASH = "0x" + "b".repeat(64);
    private static final Evidence EVIDENCE = new Evidence(10, BLOCK_HASH);
    private final Web3j rpc = mock(Web3j.class);
    private RootTransactions client;
    private Prepared tx;

    @BeforeEach
    void setUp() throws IOException {
        var besu = new BesuAnchorProperties();
        besu.setContractAddress(CONTRACT);
        var root = new RootAnchorProperties();
        root.setSignerPrivateKey("0".repeat(63) + "3");
        root.setConfirmationDepth(3);
        client = new RootTransactions(besu, root, ObservationRegistry.NOOP, new SimpleMeterRegistry(), rpc);
        byte[] bytes = {1, 2, 3};
        tx = new Prepared(client.account(), CONTRACT, BigInteger.ONE, bytes, Numeric.toHexString(Hash.sha3(bytes)), 3, null);

        var chain = new EthChainId();
        chain.setResult("0x539");
        doReturn(reply(chain)).when(rpc).ethChainId();
    }

    @Test
    void missingReceiptRebroadcastsExactBytesOnlyIfTheNonceIsStillFree() throws IOException {
        doReturn(reply(new EthGetTransactionReceipt())).when(rpc).ethGetTransactionReceipt(tx.hash());
        doReturn(reply(new EthTransaction())).when(rpc).ethGetTransactionByHash(tx.hash());
        var nonce = new EthGetTransactionCount();
        nonce.setResult("0x2");
        doReturn(reply(nonce)).when(rpc).ethGetTransactionCount(any(), any());
        assertIndeterminate(client.inspect(tx, ROOT), "NONCE_UNRESOLVED");
        verify(rpc, never()).ethSendRawTransaction(any());

        nonce.setResult("0x1");
        var sent = new EthSendTransaction();
        sent.setResult(tx.hash());
        doReturn(reply(sent)).when(rpc).ethSendRawTransaction("0x010203");
        assertThat(client.inspect(tx, ROOT).state()).isEqualTo(TrustDigestAnchorState.SUBMITTED);
        verify(rpc).ethSendRawTransaction("0x010203");
    }

    @Test
    void priorReceiptThatDisappearsOrChangesNeverTriggersASecondSubmission() throws IOException {
        var observed = new Prepared(tx.account(), tx.contract(), tx.nonce(), tx.bytes(), tx.hash(), tx.depth(), EVIDENCE);
        var receipt = new EthGetTransactionReceipt();
        doReturn(reply(receipt)).when(rpc).ethGetTransactionReceipt(tx.hash());
        assertIndeterminate(client.inspect(observed, ROOT), "RECEIPT_MISSING");

        var moved = RootAnchorRpcFixture.receipt(tx, "0x1", EVIDENCE);
        moved.setBlockHash("0x" + "c".repeat(64));
        receipt.setResult(moved);
        assertIndeterminate(client.inspect(observed, ROOT), "RECEIPT_CHANGED");
        verify(rpc, never()).ethSendRawTransaction(any());
    }

    @Test
    void aDefinitiveRejectionWithAnOccupiedNonceKeepsItReservedAndARejectedRetryRemainsUncertain() throws IOException {
        var response = new EthSendTransaction();
        response.setError(new Response.Error(-32003, "Intrinsic gas exceeds gas limit"));
        doReturn(reply(response)).when(rpc).ethSendRawTransaction("0x010203");
        var nonce = new EthGetTransactionCount();
        nonce.setResult("0x2");
        doReturn(reply(nonce)).when(rpc).ethGetTransactionCount(any(), any());

        assertThat(client.broadcast(tx, true)).isEqualTo(new TrustRootAnchorWork.Result(
                TrustDigestAnchorState.FAILED, "TRANSACTION_REJECTED", null, UNRESOLVED));
        assertIndeterminate(client.broadcast(tx, false), "BROADCAST_UNCERTAIN");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "-32002|Transaction pool not enabled. (Either txpool explicitly disabled, or node not yet in sync).",
            "-32000|Known transaction"
    })
    void unresolvedBesuFirstSendStaysEligibleForReconciliation(int code, String message) throws IOException {
        var response = new EthSendTransaction();
        response.setError(new Response.Error(code, message));
        doReturn(reply(response)).when(rpc).ethSendRawTransaction("0x010203");

        var result = client.broadcast(tx, true);
        assertIndeterminate(result, "BROADCAST_UNCERTAIN");
        assertThat(result.terminal()).isFalse();
        assertThat(result.nonceDisposition()).isEqualTo(UNRESOLVED);
    }

    @Test
    void revertedReceiptWaitsForDepthThenFailsAndReleasesTheConsumedNonce() throws IOException {
        includedReceipt(rpc, tx, ROOT, EVIDENCE, "0x0", BLOCK_HASH);
        var tip = new EthBlockNumber();
        tip.setResult("0xb");
        doReturn(reply(tip)).when(rpc).ethBlockNumber();

        assertThat(client.inspect(tx, ROOT)).isEqualTo(
                new TrustRootAnchorWork.Result(TrustDigestAnchorState.SUBMITTED, null, EVIDENCE, UNRESOLVED));
        tip.setResult("0xc");
        assertThat(client.inspect(tx, ROOT)).isEqualTo(
                new TrustRootAnchorWork.Result(TrustDigestAnchorState.FAILED, "TRANSACTION_REVERTED", EVIDENCE, CONSUMED));
    }

    @Test
    void nonCanonicalReceiptDoesNotConfirmEvenIfItReportsSuccess() throws IOException {
        includedReceipt(rpc, tx, ROOT, EVIDENCE, "0x1", "0x" + "c".repeat(64));
        assertIndeterminate(client.inspect(tx, ROOT), "RECEIPT_INCONSISTENT");
        verify(rpc, never()).ethBlockNumber();
    }

    @Test
    void successfulCanonicalReceiptStillNeedsRegistryEvidence() throws IOException {
        includedReceipt(rpc, tx, ROOT, EVIDENCE, "0x1", BLOCK_HASH);
        var tip = new EthBlockNumber();
        tip.setResult("0xc");
        doReturn(reply(tip)).when(rpc).ethBlockNumber();
        var absentRoot = new EthCall();
        absentRoot.setResult("0x" + "0".repeat(64));
        doReturn(reply(absentRoot)).when(rpc).ethCall(any(), any());

        assertIndeterminate(client.inspect(tx, ROOT), "ANCHOR_EVIDENCE_MISSING");
    }

    private static void assertIndeterminate(TrustRootAnchorWork.Result result, String failure) {
        assertThat(result.state()).isEqualTo(INDETERMINATE);
        assertThat(result.failure()).isEqualTo(failure);
    }
}
