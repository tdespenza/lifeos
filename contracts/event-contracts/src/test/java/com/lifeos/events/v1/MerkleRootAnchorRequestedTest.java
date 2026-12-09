package com.lifeos.events.v1;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.UUID;
import org.junit.jupiter.api.Test;

class MerkleRootAnchorRequestedTest {

    @Test
    void eventDataContainsOnlyTheOpaqueRequestId() {
        UUID id = UUID.randomUUID();
        assertEquals(id, new MerkleRootAnchorRequestedV1(id).requestId());
        var components = MerkleRootAnchorRequestedV1.class.getRecordComponents();
        assertEquals(1, components.length);
        assertEquals("requestId", components[0].getName());
        assertEquals(UUID.class, components[0].getType());
        assertThrows(NullPointerException.class, () -> new MerkleRootAnchorRequestedV1(null));
    }
}
