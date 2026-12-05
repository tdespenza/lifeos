package com.lifeos.trustledger.anchor;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.lifeos.trustledger.anchor.TrustRootAnchorWork.Evidence;
import com.lifeos.trustledger.anchor.TrustRootAnchorWork.Prepared;
import java.io.IOException;
import java.math.BigInteger;
import java.util.List;
import org.web3j.crypto.Hash;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.Request;
import org.web3j.protocol.core.Response;
import org.web3j.protocol.core.methods.response.EthBlock;
import org.web3j.protocol.core.methods.response.EthGetTransactionReceipt;
import org.web3j.protocol.core.methods.response.EthTransaction;
import org.web3j.protocol.core.methods.response.Transaction;
import org.web3j.protocol.core.methods.response.TransactionReceipt;
import org.web3j.utils.Numeric;

final class RootAnchorRpcFixture {

    private RootAnchorRpcFixture() {}

    static void includedReceipt(Web3j rpc, Prepared tx, String root, Evidence evidence, String status,
                                String canonicalHash) throws IOException {
        var receipt = new EthGetTransactionReceipt();
        receipt.setResult(receipt(tx, status, evidence));
        doReturn(reply(receipt)).when(rpc).ethGetTransactionReceipt(tx.hash());

        var included = new Transaction();
        included.setHash(tx.hash());
        included.setFrom(tx.account().address());
        included.setTo(tx.contract());
        included.setNonce(Numeric.encodeQuantity(tx.nonce()));
        included.setInput(Hash.sha3String("anchorRoot(bytes32)").substring(0, 10) + root);
        included.setBlockNumber(Numeric.encodeQuantity(BigInteger.valueOf(evidence.block())));
        included.setBlockHash(evidence.blockHash());
        var transaction = new EthTransaction();
        transaction.setResult(included);
        doReturn(reply(transaction)).when(rpc).ethGetTransactionByHash(tx.hash());

        var block = new EthBlock.Block();
        block.setHash(canonicalHash);
        var canonical = new EthBlock();
        canonical.setResult(block);
        doReturn(reply(canonical)).when(rpc).ethGetBlockByNumber(any(), anyBoolean());
    }

    static TransactionReceipt receipt(Prepared tx, String status, Evidence evidence) {
        var receipt = new TransactionReceipt();
        receipt.setStatus(status);
        receipt.setTransactionHash(tx.hash());
        receipt.setBlockNumber(Numeric.encodeQuantity(BigInteger.valueOf(evidence.block())));
        receipt.setBlockHash(evidence.blockHash());
        receipt.setFrom(tx.account().address());
        receipt.setTo(tx.contract());
        receipt.setLogs(List.of());
        return receipt;
    }

    @SuppressWarnings("unchecked")
    static <T extends Response<?>> Request<?, T> reply(T response) throws IOException {
        Request<?, T> request = mock(Request.class);
        when(request.send()).thenReturn(response);
        return request;
    }
}
