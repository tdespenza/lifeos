package com.lifeos.desktop;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;

/** Holds an origin's exclusive ownership and its non-secret durable session marker. */
final class SessionOwnership implements AutoCloseable {
    private static final Set<PosixFilePermission> DIRECTORY_MODE = PosixFilePermissions.fromString("rwx------");
    private static final Set<PosixFilePermission> FILE_MODE = PosixFilePermissions.fromString("rw-------");
    private final Path directory;
    private final Path marker;
    private final String namespace;
    private final FileChannel channel;
    private final FileLock lock;

    private SessionOwnership(Path directory, String namespace, FileChannel channel, FileLock lock) {
        this.directory = directory;
        this.marker = directory.resolve(namespace + ".state");
        this.namespace = namespace;
        this.channel = channel;
        this.lock = lock;
    }

    static SessionOwnership acquire(Path directory, ApiOrigin origin) throws IOException {
        directory = directory.toAbsolutePath().normalize();
        Path parent = directory.getParent();
        if (parent == null || Files.isSymbolicLink(parent) || !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Session directory parent is unavailable");
        }
        try {
            Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(DIRECTORY_MODE));
        } catch (java.nio.file.FileAlreadyExistsException ignored) {
            // Validate the existing directory below.
        } catch (UnsupportedOperationException exception) {
            throw new IOException("Secure session directory permissions are unavailable", exception);
        }
        validate(directory, parent, DIRECTORY_MODE, true);
        String namespace = namespace(origin);
        Path lockPath = directory.resolve(namespace + ".lock");
        FileChannel channel = null;
        try {
            try {
                Files.createFile(lockPath, PosixFilePermissions.asFileAttribute(FILE_MODE));
            } catch (java.nio.file.FileAlreadyExistsException ignored) {
                // Lock files are deliberately retained between runs.
            }
            validate(lockPath, parent, FILE_MODE, false);
            channel = FileChannel.open(lockPath, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            FileLock lock = channel.tryLock();
            if (lock == null) throw new IOException("Another LifeOS instance owns this origin");
            return new SessionOwnership(directory, namespace, channel, lock);
        } catch (IOException | RuntimeException exception) {
            if (channel != null) channel.close();
            if (exception instanceof OverlappingFileLockException) {
                throw new IOException("Another LifeOS instance owns this origin", exception);
            }
            throw exception;
        }
    }

    private static void validate(Path path, Path parent, Set<PosixFilePermission> permissions, boolean directory)
            throws IOException {
        try {
            if (Files.isSymbolicLink(path)
                    || !(directory ? Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                                   : Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    || !Files.getOwner(path, LinkOption.NOFOLLOW_LINKS).equals(Files.getOwner(parent))
                    || !Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS).equals(permissions)
                    || (!directory && ((Number) Files.getAttribute(path, "unix:nlink", LinkOption.NOFOLLOW_LINKS))
                            .longValue() != 1)) {
                throw new IOException("Unsafe session coordination permissions");
            }
        } catch (UnsupportedOperationException | IllegalArgumentException exception) {
            throw new IOException("Secure session coordination is unavailable", exception);
        }
    }

    private static String namespace(ApiOrigin origin) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(origin.uri().toASCIIString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 unavailable", exception);
        }
    }

    /** Returns null for a missing marker; malformed markers are errors, never valid sessions. */
    Marker read() throws IOException {
        requireLock();
        if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) return null;
        validate(marker, directory.getParent(), FILE_MODE, false);
        if (Files.size(marker) > 256) throw new IOException("Invalid session marker");
        String[] fields = Files.readString(marker, StandardCharsets.US_ASCII).split("\\n", -1);
        try {
            if (fields.length != 5 || !"1".equals(fields[0]) || !namespace.equals(fields[1])
                    || !fields[4].isEmpty()) throw new IllegalArgumentException();
            return new Marker(Phase.valueOf(fields[2]), UUID.fromString(fields[3]));
        } catch (IllegalArgumentException exception) {
            throw new IOException("Invalid session marker", exception);
        }
    }

    /** A successful return means marker content and directory entry were forced to disk. */
    void write(Phase phase, UUID generation) throws IOException {
        requireLock();
        byte[] bytes = ("1\n" + namespace + "\n" + phase + "\n" + generation + "\n")
                .getBytes(StandardCharsets.US_ASCII);
        Path temporary = Files.createTempFile(directory, ".marker-", ".tmp",
                PosixFilePermissions.asFileAttribute(FILE_MODE));
        try {
            try (FileChannel output = FileChannel.open(temporary, StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) output.write(buffer);
                output.force(true);
            }
            Files.move(temporary, marker, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            try (FileChannel dir = FileChannel.open(directory, StandardOpenOption.READ)) {
                dir.force(true);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private void requireLock() throws IOException {
        if (!lock.isValid() || !channel.isOpen()) throw new IOException("Session ownership was lost");
    }

    @Override
    public void close() throws IOException {
        try {
            lock.release();
        } finally {
            channel.close();
        }
    }

    enum Phase { PENDING, READY }

    record Marker(Phase phase, UUID generation) { }
}
