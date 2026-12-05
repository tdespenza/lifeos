package com.lifeos.desktop;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

/** Real JSSE and HTTP messages over a scratch Unix socket, with no TCP listener. */
final class DesktopTlsFixture implements AutoCloseable {
    static final String HOST = "127.0.0.1";
    static final int PORT = 49193;
    static final String ACCESS = "synthetic-access";
    static final String REFRESH = "synthetic-refresh";
    static final String ROTATED = "synthetic-rotated-refresh";
    static final String SESSION = "de305d54-75b4-431b-adb2-eb6b9e546014";
    static final String OTHER_SESSION = "de305d54-75b4-431b-adb2-eb6b9e546015";
    static final String RECOVERY_SESSION = "de305d54-75b4-431b-adb2-eb6b9e546016";
    static final String RECOVERY_ACCESS = "synthetic-recovery-access";
    static final String KEY_PASSWORD = "synthetic-fixture";
    final AtomicInteger logins = new AtomicInteger();
    final AtomicInteger refreshes = new AtomicInteger();
    final AtomicInteger expiredRefreshRejections = new AtomicInteger();
    final AtomicInteger rateLimitedRefreshes = new AtomicInteger();
    final AtomicInteger rejectedLogins = new AtomicInteger();
    final AtomicInteger rejectedRegistrations = new AtomicInteger();
    final AtomicInteger revokes = new AtomicInteger();
    final AtomicInteger capacityRejections = new AtomicInteger();
    final AtomicInteger bulkRevokes = new AtomicInteger();
    final AtomicInteger validations = new AtomicInteger();
    final AtomicInteger mutations = new AtomicInteger();
    final AtomicInteger requests = new AtomicInteger();
    final AtomicInteger connections = new AtomicInteger();
    volatile ValidationPause validationPause;
    volatile boolean revoked;
    private boolean otherRevoked;
    volatile boolean atCapacity;
    volatile boolean failRevoke;
    volatile boolean unavailable;
    volatile boolean refreshExpired;
    volatile boolean rateLimitRefresh;
    volatile boolean closeBeforeTls;
    private String currentRefresh;
    private final ServerSocketChannel server;
    private final Thread listener;

    DesktopTlsFixture(Path socket, Path keys) throws Exception {
        createCertificate(keys);
        SSLContext context = serverContext(keys);
        server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        server.bind(UnixDomainSocketAddress.of(socket));
        listener = Thread.ofPlatform().daemon().start(() -> {
            while (server.isOpen()) {
                try (SocketChannel channel = server.accept()) {
                    connections.incrementAndGet();
                    if (closeBeforeTls) continue;
                    try (SSLSocket tls = wrap(context, channel)) {
                        serve(tls);
                    }
                } catch (IOException ignored) {
                    // Certificate failures and connections closed by the client are expected.
                }
            }
        });
    }

    static void createCertificate(Path keys) throws Exception {
        Process keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-J-Duser.home=" + keys.getParent(), "-genkeypair", "-alias", "fixture", "-keyalg", "EC", "-dname", "CN=" + HOST,
                "-ext", "SAN=ip:" + HOST, "-storetype", "PKCS12", "-keystore", keys.toString(),
                "-storepass", KEY_PASSWORD, "-validity", "2").redirectErrorStream(true).start();
        if (!keytool.waitFor(15, TimeUnit.SECONDS)) {
            keytool.destroyForcibly().waitFor();
            throw new IOException("Fixture certificate creation timed out");
        }
        if (keytool.exitValue() != 0) throw new IOException("Fixture certificate creation failed");
    }

    private static SSLContext serverContext(Path keys) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(keys)) {
            store.load(input, KEY_PASSWORD.toCharArray());
        }
        var managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(store, KEY_PASSWORD.toCharArray());
        var context = SSLContext.getInstance("TLS");
        context.init(managers.getKeyManagers(), null, null);
        return context;
    }

    private void serve(SSLSocket tls) throws IOException {
        var input = new BufferedInputStream(tls.getInputStream());
        String[] request = line(input).split(" ");
        Map<String, String> headers = headers(input);
        if ("100-Continue".equalsIgnoreCase(headers.get("expect"))) {
            tls.getOutputStream().write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        }
        String body = new String(input.readNBytes(Integer.parseInt(headers.getOrDefault("content-length", "0"))),
                StandardCharsets.UTF_8);
        requests.incrementAndGet();
        String path = request[1].split("[?]", 2)[0];
        String content = "";
        int status = 200;
        boolean bearer = ("Bearer " + ACCESS).equals(headers.get("authorization"));
        boolean recoveryBearer = ("Bearer " + RECOVERY_ACCESS).equals(headers.get("authorization"));
        if ("/api/v1/accounts".equals(path) && body.contains("synthetic-password")
                && headers.containsKey("idempotency-key")) {
            if (logins.get() == 0) {
                status = 201;
            } else {
                rejectedRegistrations.incrementAndGet();
                status = 409;
            }
        } else if ("/api/v1/auth/login".equals(path)) {
            if (atCapacity && body.contains("synthetic-password")) {
                capacityRejections.incrementAndGet();
                status = 409;
            } else if (body.contains("synthetic-password")) {
                logins.incrementAndGet();
                revoked = false;
                currentRefresh = REFRESH;
                content = tokens(currentRefresh);
            } else {
                rejectedLogins.incrementAndGet();
                status = 401;
            }
        } else if ("/api/v1/auth/refresh".equals(path)) {
            if (rateLimitRefresh) {
                rateLimitedRefreshes.incrementAndGet();
                status = 429;
                content = "{\"code\":\"RATE_LIMIT_EXCEEDED\"}";
            } else if (currentRefresh == null || !body.contains("\"" + currentRefresh + "\"")
                    || !headers.containsKey("idempotency-key") || revoked) {
                status = 401;
            } else if (refreshExpired) {
                expiredRefreshRejections.incrementAndGet();
                status = 401;
            } else {
                refreshes.incrementAndGet();
                currentRefresh = REFRESH.equals(currentRefresh) ? ROTATED : REFRESH;
                content = tokens(currentRefresh);
            }
        } else if ("POST".equals(request[0]) && path.equals("/api/v1/auth/sessions/" + SESSION + "/revoke")
                && (bearer || recoveryBearer) && !revoked) {
            if (failRevoke && !recoveryBearer) {
                status = 503;
            } else {
                revokes.incrementAndGet();
                revoked = true;
                status = 204;
            }
        } else if ("POST".equals(request[0]) && path.equals("/api/v1/auth/sessions/" + OTHER_SESSION + "/revoke")
                && recoveryBearer) {
            revokes.incrementAndGet();
            otherRevoked = true;
            status = 204;
        } else if ("POST".equals(request[0]) && path.equals("/api/v1/auth/sessions/revoke-others") && recoveryBearer) {
            bulkRevokes.incrementAndGet();
            revoked = true;
            otherRevoked = true;
            status = 204;
        } else if ("/api/v1/auth/sessions".equals(path) && recoveryBearer) {
            content = "{\"sessions\":[" + device(SESSION, revoked, false) + "," + device(OTHER_SESSION, otherRevoked, false)
                    + "," + device(RECOVERY_SESSION, false, true) + "],\"nextCursor\":null}";
        } else if ("/api/v1/auth/sessions".equals(path) && bearer) {
            validations.incrementAndGet();
            var pause = validationPause;
            if (pause != null) pause.awaitRelease();
            status = revoked ? 401 : unavailable ? 503 : 200;
            content = "{\"sessions\":[]}";
        } else if (path.equals("/api/v1/analytics/dashboard") && bearer && !revoked) {
            content = "{\"title\":\"Synthetic workspace record\"}";
        } else if (path.equals("/api/v1/media/sessions") && bearer && !revoked) {
            content = "{\"title\":\"Synthetic ended session\"}";
        } else if (path.endsWith("/post-session/tasks") && request[0].equals("POST") && bearer && !revoked
                && headers.containsKey("idempotency-key") && "\"0\"".equals(headers.get("if-match"))
                && body.contains("Synthetic action")) {
            mutations.incrementAndGet();
            status = 201;
        } else {
            status = 401;
        }
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        tls.getOutputStream().write(("HTTP/1.1 " + status + " Fixture\r\nContent-Length: " + bytes.length
                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        tls.getOutputStream().write(bytes);
    }

    private static String tokens(String refresh) {
        return "{\"sessionId\":\"" + SESSION + "\",\"accessToken\":\"" + ACCESS + "\",\"refreshToken\":\""
                + refresh + "\",\"tokenType\":\"Bearer\",\"expiresIn\":300,\"refreshExpiresIn\":3600}";
    }

    private static String device(String id, boolean revoked, boolean current) {
        return "{\"sessionId\":\"" + id + "\",\"deviceLabel\":\"Unknown device\",\"revoked\":" + revoked
                + ",\"current\":" + current + "}";
    }

    private static SSLSocket wrap(SSLContext context, SocketChannel channel) throws IOException {
        var socket = new Socket() {
            @Override public boolean isConnected() { return channel.isConnected(); }
            @Override public boolean isClosed() { return !channel.isOpen(); }
            @Override public InputStream getInputStream() { return Channels.newInputStream(channel); }
            @Override public OutputStream getOutputStream() { return Channels.newOutputStream(channel); }
            @Override public void close() throws IOException { channel.close(); }
        };
        var tls = (SSLSocket) context.getSocketFactory().createSocket(socket, HOST, PORT, true);
        tls.setUseClientMode(false);
        tls.startHandshake();
        return tls;
    }

    private static String line(InputStream input) throws IOException {
        StringBuilder line = new StringBuilder();
        for (int value; (value = input.read()) != '\n'; ) {
            if (value < 0 || line.length() == 8192) throw new IOException("Invalid fixture message");
            if (value != '\r') line.append((char) value);
        }
        return line.toString();
    }

    private static Map<String, String> headers(InputStream input) throws IOException {
        Map<String, String> result = new HashMap<>();
        for (String line; !(line = line(input)).isEmpty(); ) {
            String[] parts = line.split(":", 2);
            result.put(parts[0].toLowerCase(java.util.Locale.ROOT), parts[1].strip());
        }
        return result;
    }

    static final class ValidationPause implements AutoCloseable {
        final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);

        void awaitRelease() throws IOException {
            entered.countDown();
            try {
                if (!released.await(5, TimeUnit.SECONDS)) throw new IOException("Fixture validation pause timed out");
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IOException("Fixture validation interrupted");
            }
        }

        @Override public void close() { released.countDown(); }
    }

    @Override
    public void close() throws Exception {
        server.close();
        listener.join(5000);
        if (listener.isAlive()) throw new IOException("Fixture listener did not stop");
    }
}
