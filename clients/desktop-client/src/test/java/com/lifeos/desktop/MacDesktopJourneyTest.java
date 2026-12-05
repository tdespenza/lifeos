package com.lifeos.desktop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.NativeLibrary;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.PointerByReference;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import javafx.application.Platform;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ButtonType;
import javafx.scene.control.DialogPane;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.PasswordField;
import javafx.scene.control.TextField;
import javafx.stage.Stage;
import javafx.stage.Window;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

@EnabledOnOs(OS.MAC)
@EnabledIfSystemProperty(named = "lifeos.desktop.macJourney", matches = "true")
class MacDesktopJourneyTest {
    private static final ApiOrigin ORIGIN = origin(DesktopTlsFixture.HOST);
    private static final String PROTECTED_RECORD = "Synthetic workspace record";
    private static final byte[] KEYCHAIN_PASSWORD = "synthetic-keychain".getBytes(StandardCharsets.US_ASCII);
    @TempDir Path scratch;
    private Path socket;

    @Test
    @Timeout(120)
    void desktopResumesThroughKeychainAndHidesOnRevocationAndLogout() throws Exception {
        Path socketDirectory = Files.createTempDirectory(Path.of("."), "tls-");
        socket = socketDirectory.resolve("s");
        Path keys = scratch.resolve("tls.p12");
        Path keychainPath = scratch.resolve("fixture.keychain");
        compileInterposer();
        DesktopTlsFixture.createCertificate(scratch.resolve("unrelated.p12"));
        var reference = new PointerByReference();
        check(Keychains.INSTANCE.SecKeychainCreate(keychainPath.toString(), KEYCHAIN_PASSWORD.length,
                KEYCHAIN_PASSWORD, (byte) 0, null, reference));
        Pointer keychain = reference.getValue();
        try (var fixture = new DesktopTlsFixture(socket, keys)) {
            for (String action : new String[] {"untrusted", "wrong-host"}) {
                int before = fixture.connections.get();
                bootAndExit(action);
                assertTrue(fixture.connections.get() > before, "The probe did not reach the TLS fixture");
                assertEquals(0, fixture.requests.get(), "Rejected TLS connections carried HTTP requests");
            }

            try (var first = new Run("register")) {
                first.await("confirm-dialog");
                try (var pause = new DesktopTlsFixture.ValidationPause()) {
                    fixture.validationPause = pause;
                    assertTrue(pause.entered.await(5, TimeUnit.SECONDS), "The validation did not reach the fixture");
                    first.signal("submit-while-busy");
                    first.await("busy-feedback");
                    assertEquals(0, fixture.mutations.get());
                } finally {
                    fixture.validationPause = null;
                }
                first.await("rendered");
                assertEquals(1, fixture.logins.get());
                assertEquals(0, fixture.refreshes.get());
                assertEquals(1, fixture.mutations.get());
                first.crash();
            }
            assertStored(keychain, DesktopTlsFixture.REFRESH);

            try (var resumed = new Run("resume")) {
                resumed.await("rendered");
                assertEquals(1, fixture.logins.get());
                assertEquals(1, fixture.refreshes.get());
                assertStored(keychain, DesktopTlsFixture.ROTATED);
                fixture.unavailable = true;
                resumed.await("failed-alternate");
                assertEquals(1, fixture.rejectedLogins.get());
                assertStored(keychain, DesktopTlsFixture.ROTATED);
                assertEquals(1, fixture.refreshes.get());
                fixture.unavailable = false;
                resumed.signal("healthy");
                resumed.await("restored");
                fixture.revoked = true;
                resumed.await("recovered");
                resumed.finish();
            }

            bootAndExit("logout");
            assertEquals(1, fixture.revokes.get());
            assertNull(new NativeSessionStore(new MacKeychain(SessionOwnership.namespace(ORIGIN), keychain)).read());
            fixture.failRevoke = true;
            bootAndExit("remote-logout");
            assertEquals(1, fixture.revokes.get());

            try (var expiry = new Run("expiry")) {
                expiry.await("retry");
                assertStored(keychain, DesktopTlsFixture.REFRESH);
                assertEquals(1, fixture.refreshes.get(), "Idle expiry must not rotate the credential");
                int requests = fixture.requests.get();
                int connections = fixture.connections.get();
                fixture.closeBeforeTls = true;
                expiry.signal("offline");
                expiry.await("offline-retry");
                assertTrue(fixture.connections.get() > connections);
                assertEquals(requests, fixture.requests.get());
                assertStored(keychain, DesktopTlsFixture.REFRESH);
                fixture.closeBeforeTls = false;
                fixture.rateLimitRefresh = true;
                expiry.signal("rate-limit");
                expiry.await("rate-limited");
                assertEquals(1, fixture.rateLimitedRefreshes.get());
                assertEquals(1, fixture.refreshes.get());
                assertStored(keychain, DesktopTlsFixture.REFRESH);
                fixture.rateLimitRefresh = false;
                expiry.signal("healthy");
                expiry.await("restored");
                assertEquals(2, fixture.refreshes.get());
                fixture.refreshExpired = true;
                expiry.signal("expired");
                expiry.await("recovered");
                assertEquals(1, fixture.expiredRefreshRejections.get());
                expiry.finish();
            }
            bootAndExit("vault-failure");
        } finally {
            Keychains.INSTANCE.SecKeychainDelete(keychain);
            MacKeychain.CoreFoundation.INSTANCE.CFRelease(keychain);
            Files.deleteIfExists(socket);
            Files.deleteIfExists(socketDirectory);
        }
    }

    private static ApiOrigin origin(String host) {
        return ApiOrigin.parse("https://" + host + ":" + DesktopTlsFixture.PORT);
    }

    private void compileInterposer() throws Exception {
        Path output = scratch.resolve("compiler.log");
        Process compiler = new ProcessBuilder("/usr/bin/clang", "-Wall", "-Wextra", "-Werror",
                "-Wno-deprecated-declarations", "-dynamiclib", "-framework", "Security",
                System.getProperty("lifeos.desktop.macFixture"), "-o", scratch.resolve("fixture.dylib").toString())
                .redirectErrorStream(true).redirectOutput(output.toFile()).start();
        if (!compiler.waitFor(15, TimeUnit.SECONDS)) {
            compiler.destroyForcibly().waitFor();
            throw new IOException("Fixture compilation timed out");
        }
        assertEquals(0, compiler.exitValue(), () -> {
            try {
                return Files.readString(output);
            } catch (IOException exception) {
                return "No compiler output";
            }
        });
    }

    private void assertStored(Pointer keychain, String expected) throws Exception {
        var store = new NativeSessionStore(new MacKeychain(SessionOwnership.namespace(ORIGIN), keychain));
        assertEquals(expected, store.read().refreshToken);
        var sessionId = java.util.UUID.fromString(DesktopTlsFixture.SESSION);
        byte[] binaryId = java.nio.ByteBuffer.allocate(16).putLong(sessionId.getMostSignificantBits())
                .putLong(sessionId.getLeastSignificantBits()).array();
        try (var files = Files.walk(scratch.resolve("profile"))) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                String content = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
                for (String secret : new String[] {DesktopTlsFixture.ACCESS, DesktopTlsFixture.REFRESH,
                        DesktopTlsFixture.ROTATED, DesktopTlsFixture.SESSION,
                        new String(binaryId, StandardCharsets.ISO_8859_1)}) {
                    assertFalse(content.contains(secret), "Session material outside Keychain at " + file.getFileName());
                }
            }
        }
    }

    private void bootAndExit(String action) throws Exception {
        try (var run = new Run(action)) {
            run.finish();
        }
    }

    private final class Run implements AutoCloseable {
        private final String action;
        private final Path events;
        private final Path output;
        private final Process process;

        Run(String action) throws IOException {
            this.action = action;
            events = Files.createDirectory(scratch.resolve(action));
            output = events.resolve("output");
            Path profile = scratch.resolve("profile");
            Files.createDirectories(profile);
            Path tmp = Files.createDirectories(profile.resolve("tmp"));
            Path trust = scratch.resolve(action.equals("untrusted") ? "unrelated.p12" : "tls.p12");
            ProcessBuilder builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "--enable-native-access=ALL-UNNAMED", "-Duser.home=" + profile, "-Djava.io.tmpdir=" + tmp,
                    "-Djavax.net.ssl.trustStore=" + trust, "-Djavax.net.ssl.trustStorePassword=" + DesktopTlsFixture.KEY_PASSWORD,
                    "-cp", System.getProperty("lifeos.desktop.testClasspath"), Probe.class.getName(),
                    events.toString(), action).redirectErrorStream(true).redirectOutput(output.toFile());
            builder.environment().keySet().retainAll(java.util.Set.of("__CF_USER_TEXT_ENCODING", "LANG", "PATH"));
            builder.environment().put("HOME", profile.toString());
            builder.environment().put("CFFIXED_USER_HOME", profile.toString());
            builder.environment().put("DYLD_INSERT_LIBRARIES", scratch.resolve("fixture.dylib").toString());
            builder.environment().put("LIFEOS_FIXTURE_SOCKET", socket.toString());
            builder.environment().put("LIFEOS_FIXTURE_KEYCHAIN", scratch.resolve("fixture.keychain").toString());
            builder.environment().put("LIFEOS_API_BASE_URL", origin(action.equals("wrong-host") ? "127.0.0.2"
                    : DesktopTlsFixture.HOST).uri().toString());
            process = builder.start();
        }

        void await(String marker) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (process.isAlive() && !Files.exists(events.resolve(marker)) && System.nanoTime() < deadline) {
                Thread.sleep(40);
            }
            assertTrue(Files.exists(events.resolve(marker)), () -> action + " missing " + marker + "\n" + output());
        }

        void signal(String marker) throws IOException {
            Files.createFile(events.resolve(marker));
        }

        void finish() throws Exception {
            signal("finish");
            assertTrue(process.waitFor(20, TimeUnit.SECONDS), () -> action + " did not exit\n" + output());
            assertEquals(0, process.exitValue(), this::output);
            assertOutputRedacted();
        }

        void crash() throws Exception {
            process.destroyForcibly().waitFor();
            assertOutputRedacted();
        }

        private void assertOutputRedacted() {
            String text = output();
            for (String secret : new String[] {DesktopTlsFixture.ACCESS, DesktopTlsFixture.REFRESH,
                    DesktopTlsFixture.ROTATED, DesktopTlsFixture.SESSION, "synthetic-password"}) {
                assertFalse(text.contains(secret), "Probe output contained session material");
            }
        }

        private String output() {
            try {
                return Files.readString(output);
            } catch (IOException exception) {
                return "Probe output was unavailable";
            }
        }

        @Override
        public void close() throws InterruptedException {
            if (process.isAlive()) process.destroyForcibly().waitFor();
        }
    }

    public static final class Probe {
        public static void main(String[] args) throws Exception {
            if (NativeLibrary.getProcess().getFunction("lifeos_desktop_fixture_loaded").invokeInt(new Object[0]) != 1) {
                throw new AssertionError("The probe must use the private macOS fixture");
            }
            Path events = Path.of(args[0]);
            String action = args[1];
            var instant = new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));
            Clock clock = new Clock() {
                @Override public ZoneId getZone() { return ZoneOffset.UTC; }
                @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant.get(), zone); }
                @Override public Instant instant() { return instant.get(); }
            };
            var app = new LifeOsDesktopApplication(Duration.ofMillis(250), clock);
            Platform.startup(() -> Platform.setImplicitExit(false));
            Stage stage = fx(() -> {
                var window = new Stage();
                app.start(window);
                return window;
            });
            try {
                if (!action.equals("resume")) signIn(stage, action.equals("register"), "synthetic-password");
                switch (action) {
                    case "untrusted", "wrong-host" -> {
                        awaitRecovery(stage, false);
                        if (!fx(() -> ((Label) stage.getScene().lookup("#authentication-status")).getText()
                                .contains("Java certificate trust"))) {
                            throw new AssertionError("TLS failure did not explain how to fix certificate trust");
                        }
                    }
                    case "register" -> {
                        awaitWorkspace(stage);
                        confirmTask(stage, events);
                        Files.createFile(events.resolve("rendered"));
                    }
                    case "logout", "remote-logout" -> {
                        awaitWorkspace(stage);
                        fx(() -> {
                            button(stage, "Sign out").fire();
                            if (protectedRecordVisible(stage)) {
                                throw new AssertionError("Protected data stayed visible during logout");
                            }
                            return null;
                        });
                        awaitRecovery(stage, false);
                        boolean remoteFailed = fx(() -> stage.getScene().lookup(".remote-revocation-failure") != null);
                        if (remoteFailed != action.equals("remote-logout")) {
                            throw new AssertionError("Incorrect remote revocation status");
                        }
                    }
                    case "resume", "expiry" -> {
                        awaitWorkspace(stage);
                        Files.createFile(events.resolve("rendered"));
                        if (action.equals("expiry")) instant.updateAndGet(now -> now.plusSeconds(301));
                        awaitRecovery(stage, true);
                        if (action.equals("expiry")) {
                            Files.createFile(events.resolve("retry"));
                            await(() -> Files.exists(events.resolve("offline")));
                            retry(stage);
                            awaitRecovery(stage, true);
                            Files.createFile(events.resolve("offline-retry"));
                            await(() -> Files.exists(events.resolve("rate-limit")));
                            retry(stage);
                            awaitRecovery(stage, true);
                            Files.createFile(events.resolve("rate-limited"));
                        } else {
                            signIn(stage, false, "synthetic-bad-password");
                            awaitRecovery(stage, true);
                            Files.createFile(events.resolve("failed-alternate"));
                        }
                        await(() -> Files.exists(events.resolve("healthy")));
                        retry(stage);
                        awaitWorkspace(stage);
                        Files.createFile(events.resolve("restored"));
                        if (action.equals("expiry")) {
                            await(() -> Files.exists(events.resolve("expired")));
                            instant.updateAndGet(now -> now.plusSeconds(3601));
                            awaitRecovery(stage, true);
                            retry(stage);
                        }
                        awaitRecovery(stage, false);
                        Files.createFile(events.resolve("recovered"));
                    }
                    case "vault-failure" -> {
                        awaitWorkspace(stage);
                        var reference = new PointerByReference();
                        check(MacKeychain.Security.INSTANCE.SecKeychainCopyDefault(reference));
                        try {
                            check(Keychains.INSTANCE.SecKeychainLock(reference.getValue()));
                            awaitRecovery(stage, false);
                        } finally {
                            MacKeychain.CoreFoundation.INSTANCE.CFRelease(reference.getValue());
                        }
                    }
                    default -> throw new AssertionError("Unknown journey step");
                }
                await(() -> Files.exists(events.resolve("finish")));
            } finally {
                fx(() -> {
                    stage.hide();
                    app.stop();
                    return null;
                });
                Platform.exit();
            }
        }

        private static void signIn(Stage stage, boolean register, String password) throws InterruptedException {
            await(() -> fx(() -> stage.getScene().lookup("#sign-in") instanceof Button button && !button.isDisabled()));
            fx(() -> {
                var scene = stage.getScene();
                field(stage, "Email").setText("synthetic@example.test");
                ((PasswordField) scene.lookup(".password-field")).setText(password);
                if (register) {
                    ((CheckBox) scene.lookup(".check-box")).fire();
                    field(stage, "Display name").setText("Synthetic Test");
                }
                ((Button) scene.lookup("#sign-in")).fire();
                return null;
            });
        }

        private static TextField field(Stage stage, String prompt) {
            return stage.getScene().getRoot().lookupAll(".text-field").stream().filter(TextField.class::isInstance)
                    .map(TextField.class::cast).filter(field -> prompt.equals(field.getPromptText()))
                    .findFirst().orElseThrow();
        }

        private static void retry(Stage stage) {
            fx(() -> {
                ((Button) stage.getScene().lookup("#retry-session")).fire();
                return null;
            });
        }

        private static void awaitRecovery(Stage stage, boolean canRetry) throws InterruptedException {
            await(() -> fx(() -> {
                var scene = stage.getScene();
                return !protectedRecordVisible(stage)
                        && scene.lookup("#authentication-status") instanceof Label status
                        && status.isVisible() && !status.getText().isBlank()
                        && scene.lookup("#sign-in") instanceof Button submit && !submit.isDisabled()
                        && (scene.lookup("#retry-session") instanceof Button retry && !retry.isDisabled()) == canRetry;
            }));
        }

        @SuppressWarnings("unchecked")
        private static void confirmTask(Stage stage, Path events) throws Exception {
            fx(() -> {
                var navigation = (ListView<String>) stage.getScene().getRoot().lookupAll(".list-view").stream()
                        .filter(node -> "Primary navigation".equals(node.getAccessibleText()))
                        .findFirst().orElseThrow();
                navigation.getSelectionModel().select("Sessions");
                return null;
            });
            startConfirmation(stage);
            String statusBefore = fx(() -> ((Label) stage.getScene().lookup("#destination-status")).getText());
            Files.createFile(events.resolve("confirm-dialog"));
            await(() -> Files.exists(events.resolve("submit-while-busy")));
            fillDialog(stage, "Enter the exact extracted action text", "Synthetic action");
            await(() -> fx(() -> {
                var status = (Label) stage.getScene().lookup("#destination-status");
                return status.isVisible() && !status.getText().isBlank() && !statusBefore.equals(status.getText());
            }));
            Files.createFile(events.resolve("busy-feedback"));
            startConfirmation(stage);
            fillDialog(stage, "Enter the exact extracted action text", "Synthetic action");
            // Successful confirmation reloads the destination.
            await(() -> fx(() -> labelContains(stage, "Source loaded")));
        }

        private static void startConfirmation(Stage stage) throws Exception {
            await(() -> fx(() -> button(stage, "Confirm action item") != null && !button(stage, "Confirm action item").isDisabled()));
            Platform.runLater(() -> button(stage, "Confirm action item").fire());
            fillDialog(stage, "Enter the ended session UUID", DesktopTlsFixture.SESSION);
            fillDialog(stage, "Enter the post-session artifact version", "0");
            await(() -> fx(() -> findDialog(stage, "Enter the exact extracted action text").isPresent()));
        }

        private static void fillDialog(Stage stage, String header, String value) throws Exception {
            await(() -> fx(() -> {
                var dialog = findDialog(stage, header);
                if (dialog.isEmpty()) return false;
                ((TextField) dialog.get().lookup(".text-field")).setText(value);
                ((Button) dialog.get().lookupButton(ButtonType.OK)).fire();
                return true;
            }));
        }

        private static java.util.Optional<DialogPane> findDialog(Stage stage, String header) {
            return Window.getWindows().stream().filter(window -> window != stage && window.isShowing())
                    .map(window -> window.getScene().lookup(".dialog-pane")).filter(DialogPane.class::isInstance)
                    .map(DialogPane.class::cast).filter(pane -> header.equals(pane.getHeaderText())).findFirst();
        }

        private static Button button(Stage stage, String text) {
            return stage.getScene().getRoot().lookupAll(".button").stream().filter(Button.class::isInstance)
                    .map(Button.class::cast).filter(button -> text.equals(button.getText())).findFirst().orElse(null);
        }

        private static void awaitWorkspace(Stage stage) throws Exception {
            await(() -> fx(() -> protectedRecordVisible(stage)));
        }

        private static boolean protectedRecordVisible(Stage stage) {
            return stage.getScene().getRoot().lookupAll(".list-view").stream().map(node -> (ListView<?>) node)
                    .anyMatch(view -> visible(view) && view.getItems().contains(PROTECTED_RECORD));
        }

        private static boolean visible(javafx.scene.Node node) {
            for (var ancestor = node; ancestor != null; ancestor = ancestor.getParent()) {
                if (!ancestor.isVisible()) return false;
            }
            return true;
        }

        private static boolean labelContains(Stage stage, String fragment) {
            return stage.getScene().getRoot().lookupAll(".label").stream().map(node -> (Label) node)
                    .anyMatch(label -> label.getText() != null && label.getText().contains(fragment));
        }

        private static void await(BooleanSupplier condition) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (!condition.getAsBoolean()) {
                if (System.nanoTime() >= deadline) throw new AssertionError("Desktop state did not arrive");
                Thread.sleep(40);
            }
        }

        private static <T> T fx(java.util.concurrent.Callable<T> callback) {
            var result = new FutureTask<>(callback);
            Platform.runLater(result);
            try {
                return result.get(5, TimeUnit.SECONDS);
            } catch (Exception exception) {
                throw new AssertionError("JavaFX action failed", exception);
            }
        }
    }

    private static void check(int result) throws IOException {
        if (result != 0) throw new IOException("Scratch Keychain operation failed with status " + result);
    }

    interface Keychains extends Library {
        Keychains INSTANCE = Native.load("Security", Keychains.class);
        int SecKeychainCreate(String path, int length, byte[] password, byte prompt, Pointer access, PointerByReference keychain);
        int SecKeychainLock(Pointer keychain);
        int SecKeychainDelete(Pointer keychain);
    }
}
