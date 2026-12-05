package com.lifeos.trustledger.anchor;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.lifeos.trustledger.anchor.TrustRootAnchorWork.Account;
import com.lifeos.trustledger.anchor.TrustRootAnchorWork.Claim;
import com.lifeos.trustledger.anchor.TrustRootAnchorWork.Prepared;
import com.lifeos.trustledger.anchor.Web3jBesuTrustAnchorClient.RootTransactions;
import io.micrometer.observation.ObservationRegistry;
import java.math.BigInteger;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;

class TrustRootAnchorWorkerTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void losingTheLeaseOrFailingTheIntentWritePreventsBroadcast(boolean storeUnavailable) {
        var work = mock(TrustRootAnchorWork.class);
        var client = mock(RootTransactions.class);
        var account = new Account(1337, "0x" + "a".repeat(40));
        var claim = new Claim(UUID.randomUUID(), "b".repeat(64), UUID.randomUUID(), account, BigInteger.ONE, 1,
                null, OffsetDateTime.now(), null);
        var signed = new Prepared(account, "0x" + "c".repeat(40), BigInteger.ONE, new byte[]{1},
                "0x" + "d".repeat(64), 3, null);
        when(client.account()).thenReturn(account);
        when(client.prepare(claim.root(), claim.minimumNonce())).thenReturn(signed);
        when(work.claim(account)).thenReturn(Optional.of(claim));
        when(work.prepared(claim)).thenReturn(Optional.empty());
        var worker = new TrustRootAnchorWorker(work, new TrustRootAnchorTrace(ObservationRegistry.NOOP));
        var poller = worker.new ChainPoller(client);

        if (storeUnavailable) {
            when(work.recordIntent(claim, signed)).thenThrow(new DataAccessResourceFailureException("scratch failure"));
            assertThatThrownBy(poller::scan).isInstanceOf(IllegalStateException.class)
                    .hasMessage("Root anchor work database unavailable");
        } else {
            when(work.recordIntent(claim, signed)).thenReturn(false);
            poller.scan();
        }
        verify(work).recordIntent(claim, signed);
        verify(client, never()).broadcast(any(), anyBoolean());
    }
}
