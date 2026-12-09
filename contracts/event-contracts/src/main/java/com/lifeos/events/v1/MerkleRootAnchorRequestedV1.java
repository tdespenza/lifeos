package com.lifeos.events.v1;

import java.util.Objects;
import java.util.UUID;

/** Schedules an opaque Trust Ledger request stored in the service database. */
public record MerkleRootAnchorRequestedV1(UUID requestId) {

    public MerkleRootAnchorRequestedV1 {
        Objects.requireNonNull(requestId, "requestId must not be null");
    }
}
