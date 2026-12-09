package com.lifeos.desktop;

import java.nio.file.Path;

/** Separate-process file-lock probe used by SessionOwnershipTest. */
public final class OwnershipProbe {
    private OwnershipProbe() { }

    public static void main(String[] args) throws Exception {
        try (SessionOwnership ignored = SessionOwnership.acquire(Path.of(args[0]), ApiOrigin.parse(args[1]))) {
            System.exit(0);
        } catch (java.io.IOException exception) {
            System.exit(2);
        }
    }
}
