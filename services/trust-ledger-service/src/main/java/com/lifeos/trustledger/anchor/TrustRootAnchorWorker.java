package com.lifeos.trustledger.anchor;

import com.lifeos.trustledger.anchor.TrustRootAnchorWork.Claim;
import com.lifeos.trustledger.anchor.TrustRootAnchorWork.Prepared;
import com.lifeos.trustledger.anchor.TrustRootAnchorWork.Result;
import com.lifeos.trustledger.anchor.Web3jBesuTrustAnchorClient.RootTransactions;
import com.lifeos.trustledger.anchor.Web3jBesuTrustAnchorClient.RpcUnavailable;
import com.lifeos.trustledger.config.BesuAnchorProperties;
import com.lifeos.trustledger.config.RootAnchorProperties;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(value = "trust-ledger.root-anchor.enabled", havingValue = "true")
class TrustRootAnchorWorker {

    private final TrustRootAnchorWork work;
    private final TrustRootAnchorTrace trace;

    TrustRootAnchorWorker(TrustRootAnchorWork work, TrustRootAnchorTrace trace) {
        this.work = work;
        this.trace = trace;
    }

    @Bean(destroyMethod = "close")
    RootTransactions trustRootTransactions(
            BesuAnchorProperties besu, RootAnchorProperties root, ObservationRegistry observations,
            MeterRegistry metrics) {
        return new RootTransactions(besu, root, observations, metrics);
    }

    @Bean
    ChainPoller rootAnchorChainPoller(RootTransactions client) {
        return new ChainPoller(client);
    }

    class ChainPoller {

        private final RootTransactions client;

        ChainPoller(RootTransactions client) {
            this.client = client;
        }

        @Scheduled(fixedDelayString = "1s")
        public void scan() {
            try {
                work.claim(client.account()).ifPresent(claim ->
                        trace.run("work", claim.traceparent(), () -> {
                            try {
                                process(claim);
                            } catch (DataAccessException | TransactionException failure) {
                                throw new IllegalStateException("Root anchor work database unavailable");
                            }
                        }));
            } catch (DataAccessException | TransactionException failure) {
                throw new IllegalStateException("Root anchor claim database unavailable");
            }
        }

        private void process(Claim claim) {
            Prepared transaction = work.prepared(claim).orElse(null);
            Result result;
            if (claim.attempt() > TrustRootAnchorWork.MAX_FAILURE_ATTEMPTS) {
                // An expired final lease still needs a terminal state. It gets no further RPC.
                work.finish(claim, transaction, transaction == null ? Result.prepareUnavailable()
                        : Result.uncertain("RETRY_EXHAUSTED"));
                return;
            }
            try {
                if (transaction == null) {
                    Prepared prepared = client.prepare(claim.root(), claim.minimumNonce());
                    if (!work.recordIntent(claim, prepared)) {
                        return;
                    }
                    transaction = prepared;
                    result = client.broadcast(prepared, true);
                } else {
                    result = client.inspect(transaction, claim.root());
                }
            } catch (RpcUnavailable | ArithmeticException failure) {
                result = transaction == null ? Result.prepareUnavailable() : Result.uncertain("RPC_UNAVAILABLE");
            }
            work.finish(claim, transaction, result);
        }
    }
}
