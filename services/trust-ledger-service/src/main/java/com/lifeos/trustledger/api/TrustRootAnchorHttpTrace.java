package com.lifeos.trustledger.api;

import io.micrometer.common.KeyValue;
import org.springframework.http.server.observation.DefaultServerRequestObservationConvention;
import org.springframework.http.server.observation.ServerRequestObservationContext;
import org.springframework.stereotype.Component;

/** Keep the tracking UUID out of Trust Ledger's HTTP span attributes. */
@Component
class TrustRootAnchorHttpTrace extends DefaultServerRequestObservationConvention {

    @Override
    protected KeyValue httpUrl(ServerRequestObservationContext context) {
        if (context.getCarrier() != null
                && context.getCarrier().getRequestURI().startsWith(
                        context.getCarrier().getContextPath() + TrustRootAnchorController.PATH + "/")) {
            return KeyValue.of("http.url", TrustRootAnchorController.STATUS_PATH);
        }
        return super.httpUrl(context);
    }
}
