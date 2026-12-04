package com.lifeos.desktop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SessionOwnershipTest {
    @TempDir Path home;

    @Test
    void markerSurvivesReacquisitionAndRejectsCorruption() throws Exception {
        requirePosix();
        Path directory = home.resolve("sessions");
        ApiOrigin origin = ApiOrigin.parse("https://example.test");
        UUID generation = UUID.randomUUID();
        try (SessionOwnership owner = SessionOwnership.acquire(directory, origin)) {
            assertNull(owner.read());
            owner.write(SessionOwnership.Phase.PENDING, generation);
            assertEquals(new SessionOwnership.Marker(SessionOwnership.Phase.PENDING, generation), owner.read());
            owner.write(SessionOwnership.Phase.READY, generation);
        }
        try (SessionOwnership owner = SessionOwnership.acquire(directory, origin)) {
            assertEquals(new SessionOwnership.Marker(SessionOwnership.Phase.READY, generation), owner.read());
            try (var files = Files.list(directory)) {
                Path marker = files.filter(path -> path.toString().endsWith(".state")).findFirst().orElseThrow();
                Files.writeString(marker, "corrupt", StandardCharsets.US_ASCII);
            }
            assertThrows(java.io.IOException.class, owner::read);
        }
    }

    @Test
    void exclusiveAcrossProcessesAndIndependentAcrossOrigins() throws Exception {
        requirePosix();
        Path directory = home.resolve("sessions");
        try (SessionOwnership owner = SessionOwnership.acquire(directory, ApiOrigin.parse("https://example.test"))) {
            assertEquals(2, probe(directory, "https://example.test"));
            assertEquals(0, probe(directory, "https://other.test"));
        }
        assertEquals(0, probe(directory, "https://example.test"));
    }

    @Test
    void rejectsDirectoryAccessibleToOtherUsers() throws Exception {
        requirePosix();
        Path directory = Files.createDirectory(home.resolve("sessions"));
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxr-xr-x"));
        assertThrows(java.io.IOException.class,
                () -> SessionOwnership.acquire(directory, ApiOrigin.parse("https://example.test")));
    }

    private void requirePosix() {
        Assumptions.assumeTrue(Files.getFileAttributeView(home, java.nio.file.attribute.PosixFileAttributeView.class) != null);
    }

    private int probe(Path directory, String origin) throws Exception {
        String main = Path.of(SessionOwnership.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        String test = Path.of(OwnershipProbe.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        ProcessBuilder builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Duser.home=" + home, "-cp", main + java.io.File.pathSeparator + test,
                OwnershipProbe.class.getName(), directory.toString(), origin);
        builder.environment().clear();
        Process process = builder.start();
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            process.waitFor();
            throw new AssertionError("Ownership probe timed out");
        }
        return process.exitValue();
    }
}
