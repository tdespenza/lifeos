package com.lifeos.desktop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class ApiOriginTest {
    @Test
    void canonicalizesSchemeHostAndDefaultPort() {
        assertEquals("https://example.com", ApiOrigin.parse("HTTPS://EXAMPLE.COM:443/").uri().toString());
        assertEquals("https://example.com:8443", ApiOrigin.parse("https://example.com:8443").uri().toString());
    }

    @Test
    void rejectsUnsafeOrNonOriginInputs() {
        for (String value : new String[] {"http://localhost", "https://user@example.com", "https://example.com/path",
                "https://example.com?query", "https://example.com#fragment", "https://example.com:0",
                "https://example.com:65536", "https:///missing", "example.com", ""}) {
            assertThrows(IllegalArgumentException.class, () -> ApiOrigin.parse(value), value);
        }
        assertThrows(IllegalArgumentException.class, () -> ApiOrigin.parse(null));
    }
}
