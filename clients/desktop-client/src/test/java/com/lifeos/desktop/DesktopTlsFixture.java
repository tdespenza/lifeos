package com.lifeos.desktop;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.net.http.HttpRequest;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;

/** Real JSSE and HTTP messages over a scratch Unix socket, with no TCP listener. */
final class DesktopTlsFixture implements AutoCloseable {
    static final String HOST = "lifeos.test";
    static final String ACCESS = "synthetic-access";
    static final String REFRESH = "synthetic-refresh";
    static final String ROTATED = "synthetic-rotated-refresh";
    private static final String SESSION = "de305d54-75b4-431b-adb2-eb6b9e546014";
    private static final String KEY_PASSWORD = "synthetic-fixture";
    final AtomicInteger logins = new AtomicInteger();
    final AtomicInteger refreshes = new AtomicInteger();
    final AtomicInteger revokes = new AtomicInteger();
    final AtomicInteger validations = new AtomicInteger();
    final AtomicInteger mutations = new AtomicInteger();
    volatile boolean revoked;
    volatile boolean failRevoke;
    private final ServerSocketChannel server;
    private final Thread listener;

    DesktopTlsFixture(Path socket, Path keys) throws Exception {
        Process keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "fixture", "-keyalg", "EC", "-dname", "CN=" + HOST,
                "-ext", "SAN=dns:" + HOST, "-storetype", "PKCS12", "-keystore", keys.toString(),
                "-storepass", KEY_PASSWORD, "-validity", "2").redirectErrorStream(true).start();
        if (!keytool.waitFor(15, TimeUnit.SECONDS)) {
            keytool.destroyForcibly().waitFor();
            throw new IOException("Fixture certificate creation timed out");
        }
        if (keytool.exitValue() != 0) throw new IOException("Fixture certificate creation failed");
        SSLContext context = context(keys, true);
        server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        server.bind(UnixDomainSocketAddress.of(socket));
        listener = Thread.ofPlatform().daemon().start(() -> {
            while (server.isOpen()) {
                try (SocketChannel channel = server.accept();
                     SSLSocket tls = wrap(context, channel, HOST, false)) {
                    serve(tls);
                } catch (IOException ignored) {
                    // Certificate failures and connections closed by the client are expected.
                }
            }
        });
    }

    static SSLContext context(Path keys, boolean server) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(keys)) {
            store.load(input, KEY_PASSWORD.toCharArray());
        }
        var context = SSLContext.getInstance("TLS");
        if (server) {
            var managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            managers.init(store, KEY_PASSWORD.toCharArray());
            context.init(managers.getKeyManagers(), null, null);
        } else {
            var managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            managers.init(store);
            context.init(null, managers.getTrustManagers(), null);
        }
        return context;
    }

    static IdentityHttpClient.Exchange exchange(Path socket, SSLContext context) {
        return request -> {
            if (!"https".equals(request.uri().getScheme())) throw new IOException("Expected HTTPS");
            try (SocketChannel channel = SocketChannel.open(UnixDomainSocketAddress.of(socket));
                 SSLSocket tls = wrap(context, channel, request.uri().getHost(), true)) {
                byte[] body = requestBody(request);
                StringBuilder header = new StringBuilder(request.method()).append(' ')
                        .append(request.uri().getRawPath()).append(" HTTP/1.1\r\nHost: ")
                        .append(request.uri().getHost()).append("\r\n");
                request.headers().map().forEach((name, values) -> values.forEach(value ->
                        header.append(name).append(": ").append(value).append("\r\n")));
                header.append("Content-Length: ").append(body.length).append("\r\n\r\n");
                tls.getOutputStream().write(header.toString().getBytes(StandardCharsets.US_ASCII));
                tls.getOutputStream().write(body);
                var input = new BufferedInputStream(tls.getInputStream());
                int status = Integer.parseInt(line(input).split(" ")[1]);
                int length = Integer.parseInt(headers(input).get("content-length"));
                return new IdentityHttpClient.Response(status, input.readNBytes(length));
            }
        };
    }

    private void serve(SSLSocket tls) throws IOException {
        var input = new BufferedInputStream(tls.getInputStream());
        String[] request = line(input).split(" ");
        Map<String, String> headers = headers(input);
        String body = new String(input.readNBytes(Integer.parseInt(headers.get("content-length"))),
                StandardCharsets.UTF_8);
        String path = request[1];
        String content = "";
        int status = 200;
        boolean bearer = ("Bearer " + ACCESS).equals(headers.get("authorization"));
        if ("/api/v1/accounts".equals(path) && body.contains("synthetic-password")
                && headers.containsKey("idempotency-key")) {
            status = 201;
        } else if ("/api/v1/auth/login".equals(path) && body.contains("synthetic-password")) {
            logins.incrementAndGet();
            revoked = false;
            content = tokens(REFRESH);
        } else if ("/api/v1/auth/refresh".equals(path) && body.contains(REFRESH)
                && headers.containsKey("idempotency-key") && !revoked) {
            refreshes.incrementAndGet();
            content = tokens(ROTATED);
        } else if (path.endsWith("/revoke") && bearer && !revoked) {
            if (failRevoke) {
                status = 503;
            } else {
                revokes.incrementAndGet();
                revoked = true;
                status = 204;
            }
        } else if ("/api/v1/auth/sessions".equals(path) && bearer) {
            validations.incrementAndGet();
            status = revoked ? 401 : 200;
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
                + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        tls.getOutputStream().write(bytes);
    }

    private static String tokens(String refresh) {
        return "{\"sessionId\":\"" + SESSION + "\",\"accessToken\":\"" + ACCESS + "\",\"refreshToken\":\""
                + refresh + "\",\"tokenType\":\"Bearer\",\"expiresIn\":300,\"refreshExpiresIn\":3600}";
    }

    private static SSLSocket wrap(SSLContext context, SocketChannel channel, String host, boolean client)
            throws IOException {
        var socket = new Socket() {
            @Override public boolean isConnected() { return channel.isConnected(); }
            @Override public boolean isClosed() { return !channel.isOpen(); }
            @Override public InputStream getInputStream() { return Channels.newInputStream(channel); }
            @Override public OutputStream getOutputStream() { return Channels.newOutputStream(channel); }
            @Override public void close() throws IOException { channel.close(); }
        };
        var tls = (SSLSocket) context.getSocketFactory().createSocket(socket, host, 443, true);
        tls.setUseClientMode(client);
        if (client) {
            var parameters = tls.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            tls.setSSLParameters(parameters);
        }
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

    private static byte[] requestBody(HttpRequest request) throws IOException {
        if (request.bodyPublisher().isEmpty()) return new byte[0];
        var completed = new java.util.concurrent.CompletableFuture<byte[]>();
        var output = new java.io.ByteArrayOutputStream();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<ByteBuffer>() {
            @Override public void onSubscribe(Flow.Subscription value) { value.request(Long.MAX_VALUE); }
            @Override public void onNext(ByteBuffer buffer) {
                byte[] bytes = new byte[buffer.remaining()];
                buffer.get(bytes);
                output.writeBytes(bytes);
            }
            @Override public void onError(Throwable error) { completed.completeExceptionally(error); }
            @Override public void onComplete() { completed.complete(output.toByteArray()); }
        });
        try {
            return completed.get(5, TimeUnit.SECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IOException("Fixture request interrupted");
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException exception) {
            throw new IOException("Fixture request failed", exception);
        }
    }

    @Override
    public void close() throws Exception {
        server.close();
        listener.join(5000);
        if (listener.isAlive()) throw new IOException("Fixture listener did not stop");
    }
}
