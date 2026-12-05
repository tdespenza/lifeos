package com.lifeos.trustledger.anchor;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.UUID;

/** Owner-facing status. Receipt fields are exposed only after confirmation. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record TrustRootAnchorStatus(
        UUID trackingId,
        TrustDigestAnchorState state,
        String transactionHash,
        Long chainId,
        Long blockNumber,
        String blockHash,
        Integer confirmationDepth) {
}
