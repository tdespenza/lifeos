package com.lifeos.desktop;

import com.sun.jna.Platform;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;
import java.util.regex.Pattern;

/** Encodes only the refresh credential and its two identifiers for the selected OS vault. */
final class NativeSessionStore implements SessionCoordinator.SecureStore {
    static final String UNAVAILABLE_GUIDANCE =
            "System credential storage is unavailable. Unlock it or restore access, then try again.";
    static final int MAX_RECORD = 2048;
    private static final int HEADER = 1 + 4 * Long.BYTES;
    private static final Pattern REFRESH = Pattern.compile("[A-Za-z0-9_-]{1," + (MAX_RECORD - HEADER) + "}");
    private final Vault vault;

    NativeSessionStore(Vault vault) {
        this.vault = vault;
    }

    static NativeSessionStore open(ApiOrigin origin) throws IOException {
        String key = SessionOwnership.namespace(origin);
        try {
            if (Platform.isMac()) return new NativeSessionStore(new MacKeychain(key));
            if (Platform.isWindows()) return new NativeSessionStore(new WindowsCredentialVault(key));
            if (Platform.isLinux()) return new NativeSessionStore(new LinuxSecretService(key));
        } catch (LinkageError exception) {
            throw unavailable();
        }
        throw unavailable();
    }

    @Override
    public SessionCoordinator.Stored read() throws IOException {
        byte[] bytes;
        try {
            bytes = vault.read();
        } catch (RuntimeException | LinkageError exception) {
            throw unavailable();
        }
        if (bytes == null) return null;
        try {
            if (bytes.length <= HEADER || bytes.length > MAX_RECORD || bytes[0] != 1) {
                throw new InvalidRecord();
            }
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            buffer.get();
            UUID generation = new UUID(buffer.getLong(), buffer.getLong());
            UUID session = new UUID(buffer.getLong(), buffer.getLong());
            String refresh = new String(bytes, HEADER, buffer.remaining(), StandardCharsets.US_ASCII);
            if (!validRefresh(refresh)) throw new InvalidRecord();
            return new SessionCoordinator.Stored(session, refresh, generation);
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    @Override
    public void write(SessionCoordinator.Stored stored) throws IOException {
        if (!validRefresh(stored.refreshToken)) throw new IOException("Invalid refresh credential.");
        byte[] refresh = stored.refreshToken.getBytes(StandardCharsets.US_ASCII);
        byte[] record = ByteBuffer.allocate(HEADER + refresh.length).put((byte) 1)
                .putLong(stored.generation.getMostSignificantBits()).putLong(stored.generation.getLeastSignificantBits())
                .putLong(stored.sessionId.getMostSignificantBits()).putLong(stored.sessionId.getLeastSignificantBits())
                .put(refresh).array();
        Arrays.fill(refresh, (byte) 0);
        try {
            vault.write(record);
        } catch (RuntimeException | LinkageError exception) {
            throw unavailable();
        } finally {
            Arrays.fill(record, (byte) 0);
        }
    }

    @Override
    public void delete() throws IOException {
        try {
            vault.delete();
        } catch (RuntimeException | LinkageError exception) {
            throw unavailable();
        }
    }

    static boolean validRefresh(String value) {
        return value != null && REFRESH.matcher(value).matches();
    }

    static IOException unavailable() {
        return new IOException(UNAVAILABLE_GUIDANCE);
    }

    static final class InvalidRecord extends IOException { }

    interface Vault {
        byte[] read() throws IOException;
        void write(byte[] record) throws IOException;
        void delete() throws IOException;
    }
}
