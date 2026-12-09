package com.lifeos.trustledger.anchor;

import static com.lifeos.trustledger.anchor.TrustDigestAnchorState.CONFIRMED;
import static com.lifeos.trustledger.anchor.TrustDigestAnchorState.FAILED;
import static com.lifeos.trustledger.anchor.TrustDigestAnchorState.SUBMITTED;
import static com.lifeos.trustledger.anchor.TrustRootAnchorWork.NonceDisposition.CONSUMED;
import static com.lifeos.trustledger.anchor.TrustRootAnchorWork.NonceDisposition.REUSABLE;
import static com.lifeos.trustledger.anchor.TrustRootAnchorWork.NonceDisposition.UNRESOLVED;

import com.lifeos.trustledger.anchor.TrustRootAnchorWork.Account;
import com.lifeos.trustledger.anchor.TrustRootAnchorWork.Evidence;
import com.lifeos.trustledger.anchor.TrustRootAnchorWork.Prepared;
import com.lifeos.trustledger.anchor.TrustRootAnchorWork.Result;
import com.lifeos.trustledger.config.BesuAnchorProperties;
import com.lifeos.trustledger.config.RootAnchorProperties;
import com.lifeos.trustledger.proof.TrustDocumentProofRequest;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import java.io.IOException;
import java.math.BigInteger;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import okhttp3.OkHttpClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.web3j.abi.EventEncoder;
import org.web3j.abi.FunctionEncoder;
import org.web3j.abi.TypeReference;
import org.web3j.abi.datatypes.Event;
import org.web3j.abi.datatypes.Function;
import org.web3j.abi.datatypes.generated.Bytes32;
import org.web3j.abi.datatypes.generated.Uint256;
import org.web3j.crypto.Credentials;
import org.web3j.crypto.Hash;
import org.web3j.crypto.RawTransaction;
import org.web3j.crypto.TransactionEncoder;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.DefaultBlockParameter;
import org.web3j.protocol.core.DefaultBlockParameterName;
import org.web3j.protocol.core.Request;
import org.web3j.protocol.core.Response;
import org.web3j.protocol.core.methods.response.EthGetTransactionCount;
import org.web3j.protocol.core.methods.response.EthSendTransaction;
import org.web3j.protocol.core.methods.response.Transaction;
import org.web3j.protocol.core.methods.response.TransactionReceipt;
import org.web3j.protocol.exceptions.TransactionException;
import org.web3j.protocol.http.HttpService;
import org.web3j.tx.RawTransactionManager;
import org.web3j.tx.response.PollingTransactionReceiptProcessor;
import org.web3j.utils.Numeric;

/** Web3j adapter for a reviewed Besu contract that accepts a digest-only anchorRoot(bytes32) call. */
@Component
@ConditionalOnProperty(value = "trust-ledger.besu.enabled", havingValue = "true")
public class Web3jBesuTrustAnchorClient implements TrustAnchorClient, AutoCloseable {

    private final BesuAnchorProperties properties;
    private final Web3j web3j;
    private final Credentials credentials;

    public Web3jBesuTrustAnchorClient(BesuAnchorProperties properties) {
        this.properties = properties;
        web3j = Web3j.build(new HttpService(properties.getRpcUrl()));
        credentials = Credentials.create(properties.getPrivateKey());
    }

    @Override
    public AnchorResult anchor(TrustDocumentProofRequest request) {
        return anchorDigest(request.getChecksumSha256());
    }

    @Override
    public AnchorResult anchorDigest(String checksumSha256) {
        try {
            EthGetTransactionCount nonceResponse = web3j.ethGetTransactionCount(
                    credentials.getAddress(), DefaultBlockParameterName.PENDING)
                    .sendAsync()
                    .get(properties.getRequestTimeout().toMillis(), TimeUnit.MILLISECONDS);
            BigInteger nonce = nonceResponse.getTransactionCount();
            if (checksumSha256 == null || !checksumSha256.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("anchor digest must be a SHA-256 value");
            }
            byte[] signed = sign(properties, credentials, nonce, properties.getContractAddress(),
                    encodeDigest(properties.getFunctionName(), checksumSha256));
            EthSendTransaction response = web3j.ethSendRawTransaction(Numeric.toHexString(signed))
                    .sendAsync()
                    .get(properties.getRequestTimeout().toMillis(), TimeUnit.MILLISECONDS);
            if (response.hasError()) {
                throw new TrustAnchorUnavailableException(new IllegalStateException("Besu rejected anchor transaction"));
            }
            String transactionHash = response.getTransactionHash();
            TransactionReceipt receipt = new PollingTransactionReceiptProcessor(
                    web3j,
                    properties.getReceiptPollingInterval().toMillis(),
                    properties.getReceiptPollingAttempts())
                    .waitForTransactionReceipt(transactionHash);
            long blockNumber = receipt.getBlockNumber().longValueExact();
            return new AnchorResult(transactionHash, blockNumber);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new TrustAnchorUnavailableException(interrupted);
        } catch (java.util.concurrent.TimeoutException | java.util.concurrent.ExecutionException
                | java.io.IOException | TransactionException | ArithmeticException exception) {
            throw new TrustAnchorUnavailableException(exception);
        }
    }

    @Override
    public void close() {
        web3j.shutdown();
    }

    private static String encodeDigest(String function, String digest) {
        return FunctionEncoder.encode(new Function(function,
                List.of(new Bytes32(Numeric.hexStringToByteArray(digest))), List.of()));
    }

    private static byte[] sign(BesuAnchorProperties properties, Credentials signer, BigInteger nonce,
                               String contract, String data) {
        RawTransaction transaction = RawTransaction.createTransaction(nonce,
                BigInteger.valueOf(properties.getGasPriceWei()), BigInteger.valueOf(properties.getGasLimit()),
                contract, data);
        return TransactionEncoder.signMessage(transaction, properties.getChainId(), signer);
    }

    /** The root workflow uses a distinct RPC session and signer, with no synchronous receipt polling. */
    static final class RootTransactions implements AutoCloseable {

        private static final String ANCHORED_EVENT = EventEncoder.encode(new Event("RootAnchored",
                List.of(new TypeReference<Bytes32>(true) {}, new TypeReference<Uint256>() {})));
        private final BesuAnchorProperties besu;
        private final int depth;
        private final ObservationRegistry observations;
        private final MeterRegistry metrics;
        private final Web3j rpc;
        private final Credentials signer;
        private final Account account;
        private final String contract;

        RootTransactions(BesuAnchorProperties besu, RootAnchorProperties root, ObservationRegistry observations,
                         MeterRegistry metrics) {
            this(besu, root, observations, metrics, rootRpc(besu));
        }

        RootTransactions(BesuAnchorProperties besu, RootAnchorProperties root, ObservationRegistry observations,
                         MeterRegistry metrics, Web3j rpc) {
            this.besu = besu;
            this.depth = root.getConfirmationDepth();
            this.observations = observations;
            this.metrics = metrics;
            String key = root.getSignerPrivateKey();
            if (key == null || !key.matches("[0-9a-fA-F]{64}") || key.equalsIgnoreCase(besu.getPrivateKey())
                    || besu.getContractAddress() == null || !besu.getContractAddress().matches("0x[0-9a-fA-F]{40}")) {
                throw new IllegalArgumentException("Root anchoring requires its own signer and a contract address");
            }
            this.signer = Credentials.create(key);
            this.account = new Account(besu.getChainId(), signer.getAddress().toLowerCase(Locale.ROOT));
            this.contract = besu.getContractAddress().toLowerCase(Locale.ROOT);
            this.rpc = rpc;
        }

        Account account() {
            return account;
        }

        Prepared prepare(String root, BigInteger minimumNonce) {
            requireChain(account);
            BigInteger latest = nonce(account, DefaultBlockParameterName.LATEST);
            BigInteger pending = nonce(account, DefaultBlockParameterName.PENDING);
            // A gap, an unrelated transaction, or a rollback below the stored floor requires operator review.
            if (!latest.equals(pending) || (minimumNonce.signum() > 0 && !latest.equals(minimumNonce))) {
                throw new RpcUnavailable();
            }
            String code = call("contract", rpc.ethGetCode(contract, DefaultBlockParameterName.LATEST)).getCode();
            if (code == null || code.equals("0x")) {
                throw new RpcUnavailable();
            }
            byte[] bytes = sign(besu, signer, pending, contract, encodeDigest("anchorRoot", root));
            return new Prepared(account, contract, pending, bytes, Numeric.toHexString(Hash.sha3(bytes)), depth, null);
        }

        Result broadcast(Prepared tx, boolean firstAttempt) {
            if (!tx.hash().equals(Numeric.toHexString(Hash.sha3(tx.bytes())))) {
                return Result.uncertain("TRANSACTION_IDENTITY_MISMATCH");
            }
            EthSendTransaction response = send("broadcast", rpc.ethSendRawTransaction(Numeric.toHexString(tx.bytes())));
            if (!response.hasError()) {
                return tx.hash().equalsIgnoreCase(response.getTransactionHash())
                        ? new Result(SUBMITTED, null, null, UNRESOLVED)
                        : Result.uncertain("RPC_HASH_MISMATCH");
            }
            if (firstAttempt && definitiveRejection(response.getError())) {
                // A validation rejection answers this send. The chain and pool must also
                // agree that the reserved nonce is free before another request can use it.
                boolean reusable = false;
                try {
                    requireChain(tx.account());
                    reusable = nonceIsFree(tx);
                } catch (RpcUnavailable | ArithmeticException ignored) {
                    // Leave the reservation attached to the failed request for reconciliation.
                }
                return new Result(FAILED, "TRANSACTION_REJECTED", null, reusable ? REUSABLE : UNRESOLVED);
            }
            // A replay may follow an accepted submission. Known-transaction and nonce errors
            // also give no evidence that the original hash will never be included.
            return Result.uncertain("BROADCAST_UNCERTAIN");
        }

        private static boolean definitiveRejection(Response.Error error) {
            String message = error.getMessage();
            // Besu reuses RPC codes across errors. Match the transaction validation response
            // as well as its code so a disabled pool or a different RPC failure stays uncertain.
            return switch (error.getCode()) {
                case -32002 -> "Invalid signature".equals(message);
                case -32003 -> "Intrinsic gas exceeds gas limit".equals(message);
                case -32004 -> "Upfront cost exceeds account balance".equals(message);
                case -32005 -> "Transaction gas limit exceeds block gas limit".equals(message)
                        || "Transaction gas limit cap exceeded".equals(message);
                case -32007 -> "Sender account not authorized to send transactions".equals(message);
                case -32009 -> "Gas price below configured minimum gas price".equals(message)
                        || "Gas price below current base fee".equals(message);
                case -32000 -> "Transaction fee cap exceeded".equals(message) || "Wrong chainId".equals(message)
                        || "intrinsic gas too low".equalsIgnoreCase(message) || "invalid sender".equalsIgnoreCase(message);
                default -> false;
            };
        }

        private boolean nonceIsFree(Prepared tx) {
            return tx.nonce().equals(nonce(tx.account(), DefaultBlockParameterName.LATEST))
                    && tx.nonce().equals(nonce(tx.account(), DefaultBlockParameterName.PENDING));
        }

        Result inspect(Prepared tx, String root) {
            requireChain(tx.account());
            var receipt = call("receipt", rpc.ethGetTransactionReceipt(tx.hash())).getTransactionReceipt();
            if (receipt.isPresent()) {
                return inspectReceipt(tx, root, receipt.orElseThrow());
            }
            if (tx.receipt() != null) {
                return Result.uncertain("RECEIPT_MISSING");
            }
            var found = call("transaction", rpc.ethGetTransactionByHash(tx.hash())).getTransaction();
            if (found.isPresent()) {
                return matchesTransaction(tx, root, found.orElseThrow())
                        ? new Result(SUBMITTED, null, null, UNRESOLVED)
                        : Result.uncertain("TRANSACTION_IDENTITY_MISMATCH");
            }
            // A consumed nonce with no matching hash may reflect node divergence or an outside sender.
            if (!nonceIsFree(tx)) {
                return Result.uncertain("NONCE_UNRESOLVED");
            }
            return broadcast(tx, false);
        }

        private Result inspectReceipt(Prepared tx, String root, TransactionReceipt receipt) {
            if (!tx.hash().equalsIgnoreCase(receipt.getTransactionHash())
                    || !tx.contract().equalsIgnoreCase(receipt.getTo())
                    || !tx.account().address().equalsIgnoreCase(receipt.getFrom())
                    || receipt.getBlockHash() == null || !receipt.getBlockHash().matches("0x[0-9a-fA-F]{64}")
                    || receipt.getBlockNumberRaw() == null
                    || (!"0x1".equals(receipt.getStatus()) && !"0x0".equals(receipt.getStatus()))) {
                return Result.uncertain("RECEIPT_MISMATCH");
            }
            long block = receipt.getBlockNumber().longValueExact();
            Evidence evidence = new Evidence(block, receipt.getBlockHash().toLowerCase(Locale.ROOT));
            if (tx.receipt() != null && !tx.receipt().equals(evidence)) {
                return Result.uncertain("RECEIPT_CHANGED");
            }

            Transaction included = call("transaction", rpc.ethGetTransactionByHash(tx.hash()))
                    .getTransaction().orElse(null);
            if (included == null || !matchesTransaction(tx, root, included)
                    || !evidence.blockHash().equalsIgnoreCase(included.getBlockHash())
                    || !receipt.getBlockNumber().equals(included.getBlockNumber())
                    || !canonical(evidence)) {
                return Result.uncertain("RECEIPT_INCONSISTENT");
            }

            BigInteger tip = call("head", rpc.ethBlockNumber()).getBlockNumber();
            if (tip.compareTo(BigInteger.valueOf(block).add(BigInteger.valueOf(tx.depth() - 1L))) < 0) {
                return new Result(SUBMITTED, null, evidence, UNRESOLVED);
            }
            boolean successful = receipt.isStatusOK();
            if (successful && !provesRoot(tx, root, receipt, evidence)) {
                return Result.uncertain("ANCHOR_EVIDENCE_MISSING");
            }
            if (!canonical(evidence)) {
                return Result.uncertain("RECEIPT_INCONSISTENT");
            }
            return successful ? new Result(CONFIRMED, null, evidence, CONSUMED)
                    : new Result(FAILED, "TRANSACTION_REVERTED", evidence, CONSUMED);
        }

        private boolean canonical(Evidence evidence) {
            var block = call("canonical_block", rpc.ethGetBlockByNumber(blockAt(evidence.block()), false)).getBlock();
            return block != null && evidence.blockHash().equalsIgnoreCase(block.getHash());
        }

        private boolean provesRoot(Prepared tx, String root, TransactionReceipt receipt, Evidence evidence) {
            var events = receipt.getLogs().stream()
                    .filter(log -> tx.contract().equalsIgnoreCase(log.getAddress()) && !log.getTopics().isEmpty()
                            && ANCHORED_EVENT.equalsIgnoreCase(log.getTopics().getFirst()))
                    .toList();
            if (!events.isEmpty()) {
                return events.size() == 1 && events.getFirst().getTopics().size() == 2
                        && ("0x" + root).equalsIgnoreCase(events.getFirst().getTopics().get(1))
                        && tx.hash().equalsIgnoreCase(events.getFirst().getTransactionHash())
                        && evidence.blockHash().equalsIgnoreCase(events.getFirst().getBlockHash())
                        && !events.getFirst().isRemoved();
            }
            // Duplicate roots do not emit an event. Authenticate the existing state at the inclusion height.
            var verify = org.web3j.protocol.core.methods.request.Transaction.createEthCallTransaction(
                    tx.account().address(), tx.contract(), encodeDigest("isAnchored", root));
            return ("0x" + "0".repeat(63) + "1").equals(call("anchored", rpc.ethCall(verify,
                    blockAt(evidence.block()))).getValue());
        }

        private static boolean matchesTransaction(Prepared tx, String root, Transaction included) {
            return tx.hash().equalsIgnoreCase(included.getHash())
                    && tx.contract().equalsIgnoreCase(included.getTo())
                    && tx.account().address().equalsIgnoreCase(included.getFrom())
                    && tx.nonce().equals(included.getNonce())
                    && encodeDigest("anchorRoot", root).equalsIgnoreCase(included.getInput());
        }

        private static DefaultBlockParameter blockAt(long number) {
            return DefaultBlockParameter.valueOf(BigInteger.valueOf(number));
        }

        private void requireChain(Account expected) {
            if (!BigInteger.valueOf(expected.chainId()).equals(call("chain", rpc.ethChainId()).getChainId())) {
                throw new RpcUnavailable();
            }
        }

        private BigInteger nonce(Account expected, DefaultBlockParameterName block) {
            return call("nonce", rpc.ethGetTransactionCount(expected.address(), block)).getTransactionCount();
        }

        private <T extends Response<?>> T call(String operation, Request<?, T> request) {
            T response = send(operation, request);
            if (response.hasError()) {
                throw new RpcUnavailable();
            }
            return response;
        }

        private <T extends Response<?>> T send(String operation, Request<?, T> request) {
            Observation observation = Observation.createNotStarted("trust.root.anchor.rpc", observations)
                    .lowCardinalityKeyValue("operation", operation);
            return observation.observe(() -> {
                T response;
                try {
                    response = request.send();
                } catch (IOException | RuntimeException failure) {
                    // Web3j exceptions can contain raw responses or transaction bytes.
                    throw rpcFailure(operation);
                }
                if (response.hasError()) {
                    observation.error(rpcFailure(operation));
                }
                return response;
            });
        }

        private RpcUnavailable rpcFailure(String operation) {
            metrics.counter("trust.root.anchor.rpc.failures", "operation", operation).increment();
            return new RpcUnavailable();
        }

        private static Web3j rootRpc(BesuAnchorProperties besu) {
            OkHttpClient http = new OkHttpClient.Builder().callTimeout(besu.getRequestTimeout())
                    .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
                    .addInterceptor(chain -> {
                        var request = chain.request().newBuilder();
                        W3CTraceContextPropagator.getInstance().inject(Context.current(), request, (builder, key, val) -> {
                            if ("traceparent".equals(key)) {
                                builder.header(key, val);
                            }
                        });
                        return chain.proceed(request.build());
                    }).build();
            return Web3j.build(new HttpService(besu.getRpcUrl(), http));
        }

        @Override
        public void close() {
            rpc.shutdown();
        }
    }

    static final class RpcUnavailable extends RuntimeException {

        RpcUnavailable() {
            super("Root anchor chain RPC unavailable");
        }
    }
}
