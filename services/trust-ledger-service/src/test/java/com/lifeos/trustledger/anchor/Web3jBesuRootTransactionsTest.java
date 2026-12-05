package com.lifeos.trustledger.anchor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.lifeos.trustledger.anchor.TrustRootAnchorWork.Evidence;
import com.lifeos.trustledger.anchor.TrustRootAnchorWork.Prepared;
import com.lifeos.trustledger.anchor.Web3jBesuTrustAnchorClient.RootTransactions;
import com.lifeos.trustledger.config.BesuAnchorProperties;
import com.lifeos.trustledger.config.RootAnchorProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import java.io.IOException;
import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.web3j.crypto.Hash;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.Request;
import org.web3j.protocol.core.Response;
import org.web3j.protocol.core.methods.response.EthBlock;
import org.web3j.protocol.core.methods.response.EthBlockNumber;
import org.web3j.protocol.core.methods.response.EthChainId;
import org.web3j.protocol.core.methods.response.EthGetTransactionCount;
import org.web3j.protocol.core.methods.response.EthGetTransactionReceipt;
import org.web3j.protocol.core.methods.response.EthSendTransaction;
import org.web3j.protocol.core.methods.response.EthTransaction;
import org.web3j.protocol.core.methods.response.Transaction;
import org.web3j.protocol.core.methods.response.TransactionReceipt;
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
        doReturn(request(chain)).when(rpc).ethChainId();
    }

    @Test
    void missingReceiptRebroadcastsExactBytesOnlyIfTheNonceIsStillFree() throws IOException {
        doReturn(request(new EthGetTransactionReceipt())).when(rpc).ethGetTransactionReceipt(tx.hash());
        doReturn(request(new EthTransaction())).when(rpc).ethGetTransactionByHash(tx.hash());
        var nonce = new EthGetTransactionCount();
        nonce.setResult("0x2");
        doReturn(request(nonce)).when(rpc).ethGetTransactionCount(any(), any());
        assertThat(client.inspect(tx, ROOT).failure()).isEqualTo("NONCE_UNRESOLVED");
        verify(rpc, never()).ethSendRawTransaction(any());

        nonce.setResult("0x1");
        var sent = new EthSendTransaction();
        sent.setResult(tx.hash());
        doReturn(request(sent)).when(rpc).ethSendRawTransaction("0x010203");
        assertThat(client.inspect(tx, ROOT).state()).isEqualTo(TrustDigestAnchorState.SUBMITTED);
        verify(rpc).ethSendRawTransaction("0x010203");
    }

    @Test
    void priorReceiptThatDisappearsOrChangesNeverTriggersASecondSubmission() throws IOException {
        var observed = new Prepared(tx.account(), tx.contract(), tx.nonce(), tx.bytes(), tx.hash(), tx.depth(), EVIDENCE);
        var receipt = new EthGetTransactionReceipt();
        doReturn(request(receipt)).when(rpc).ethGetTransactionReceipt(tx.hash());
        assertThat(client.inspect(observed, ROOT).failure()).isEqualTo("RECEIPT_MISSING");

        var moved = receipt("0x1");
        moved.setBlockHash("0x" + "c".repeat(64));
        receipt.setResult(moved);
        assertThat(client.inspect(observed, ROOT).failure()).isEqualTo("RECEIPT_CHANGED");
        verify(rpc, never()).ethSendRawTransaction(any());
    }

    @Test
    void definitiveFirstRejectionIsFailedButARejectedRetryRemainsUncertain() throws IOException {
        var response = new EthSendTransaction();
        response.setError(new Response.Error(-32000, "invalid sender"));
        doReturn(request(response)).when(rpc).ethSendRawTransaction("0x010203");

        assertThat(client.broadcast(tx, true).state()).isEqualTo(TrustDigestAnchorState.FAILED);
        assertThat(client.broadcast(tx, false).state()).isEqualTo(TrustDigestAnchorState.INDETERMINATE);
    }

    @Test
    void revertedReceiptWaitsForDepthThenFailsAndReleasesTheConsumedNonce() throws IOException {
        setIncluded("0x0", BLOCK_HASH);
        var tip = new EthBlockNumber();
        tip.setResult("0xb");
        doReturn(request(tip)).when(rpc).ethBlockNumber();

        assertThat(client.inspect(tx, ROOT)).isEqualTo(
                new TrustRootAnchorWork.Result(TrustDigestAnchorState.SUBMITTED, null, EVIDENCE, false));
        tip.setResult("0xc");
        assertThat(client.inspect(tx, ROOT)).isEqualTo(
                new TrustRootAnchorWork.Result(TrustDigestAnchorState.FAILED, "TRANSACTION_REVERTED", EVIDENCE, true));
    }

    @Test
    void nonCanonicalReceiptDoesNotConfirmEvenIfItReportsSuccess() throws IOException {
        setIncluded("0x1", "0x" + "c".repeat(64));
        assertThat(client.inspect(tx, ROOT).failure()).isEqualTo("RECEIPT_INCONSISTENT");
        verify(rpc, never()).ethBlockNumber();
    }

    private void setIncluded(String status, String canonicalHash) throws IOException {
        var receipt = new EthGetTransactionReceipt();
        receipt.setResult(receipt(status));
        doReturn(request(receipt)).when(rpc).ethGetTransactionReceipt(tx.hash());

        var included = new Transaction();
        included.setHash(tx.hash());
        included.setFrom(tx.account().address());
        included.setTo(tx.contract());
        included.setNonce("0x1");
        included.setInput(Hash.sha3String("anchorRoot(bytes32)").substring(0, 10) + ROOT);
        included.setBlockNumber("0xa");
        included.setBlockHash(BLOCK_HASH);
        var transaction = new EthTransaction();
        transaction.setResult(included);
        doReturn(request(transaction)).when(rpc).ethGetTransactionByHash(tx.hash());

        var block = new EthBlock.Block();
        block.setHash(canonicalHash);
        var canonical = new EthBlock();
        canonical.setResult(block);
        doReturn(request(canonical)).when(rpc).ethGetBlockByNumber(any(), org.mockito.ArgumentMatchers.anyBoolean());
    }

    private TransactionReceipt receipt(String status) {
        var receipt = new TransactionReceipt();
        receipt.setStatus(status);
        receipt.setTransactionHash(tx.hash());
        receipt.setBlockNumber("0xa");
        receipt.setBlockHash(BLOCK_HASH);
        receipt.setFrom(tx.account().address());
        receipt.setTo(tx.contract());
        receipt.setLogs(List.of());
        return receipt;
    }

    @SuppressWarnings("unchecked")
    private static <T extends Response<?>> Request<?, T> request(T response) throws IOException {
        Request<?, T> request = mock(Request.class);
        when(request.send()).thenReturn(response);
        return request;
    }
}
