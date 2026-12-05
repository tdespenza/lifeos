package com.lifeos.desktop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.PointerByReference;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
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
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

@EnabledOnOs(OS.MAC)
@EnabledIfSystemProperty(named = "lifeos.desktop.macJourney", matches = "true")
class MacDesktopJourneyTest {
    private static final ApiOrigin ORIGIN = ApiOrigin.parse("https://" + DesktopTlsFixture.HOST);
    private static final byte[] KEYCHAIN_PASSWORD = "synthetic-keychain".getBytes(StandardCharsets.US_ASCII);
    @TempDir Path scratch;

    @Test
    @Timeout(100)
    void desktopResumesThroughKeychainAndHidesOnRevocationAndLogout() throws Exception {
        Path socket = scratch.resolve("tls.sock");
        Path keys = scratch.resolve("tls.p12");
        Path keychainPath = scratch.resolve("fixture.keychain");
        var reference = new PointerByReference();
        check(Keychains.INSTANCE.SecKeychainCreate(keychainPath.toString(), KEYCHAIN_PASSWORD.length,
                KEYCHAIN_PASSWORD, (byte) 0, null, reference));
        Pointer keychain = reference.getValue();
        try (var fixture = new DesktopTlsFixture(socket, keys)) {
            try (var first = new Run("register")) {
                first.await("rendered");
                bootAndExit("contended");
                assertEquals(1, fixture.logins.get());
                assertEquals(0, fixture.refreshes.get());
                assertEquals(1, fixture.mutations.get());
                first.crash();
            }
            assertStored(keychain, DesktopTlsFixture.REFRESH);
            var trust = DesktopTlsFixture.context(keys, false);
            var wrongHost = new IdentityHttpClient(ApiOrigin.parse("https://other.test"),
                    DesktopTlsFixture.exchange(socket, trust));
            var untrusted = new IdentityHttpClient(ORIGIN, DesktopTlsFixture.exchange(socket, SSLContext.getDefault()));
            for (var rejected : new IdentityHttpClient[] {wrongHost, untrusted}) {
                assertThrows(IOException.class, () -> rejected.login("synthetic@example.test", "synthetic-password", "", false));
            }
            assertEquals(1, fixture.logins.get());

            try (var resumed = new Run("resume")) {
                resumed.await("rendered");
                assertEquals(1, fixture.logins.get());
                assertEquals(1, fixture.refreshes.get());
                assertStored(keychain, DesktopTlsFixture.ROTATED);
                fixture.revoked = true;
                resumed.await("recovered");
                assertTrue(fixture.validations.get() > 0);
                resumed.finish();
            }
            bootAndExit("logout");
            assertEquals(1, fixture.revokes.get());
            assertEquals(2, fixture.logins.get());
            assertNull(new NativeSessionStore(new MacKeychain(SessionOwnership.namespace(ORIGIN), keychain)).read());
            fixture.failRevoke = true;
            bootAndExit("remote-logout");
            assertEquals(1, fixture.revokes.get());
            bootAndExit("signed-out");
            assertEquals(1, fixture.refreshes.get());

            var vault = new MacKeychain(SessionOwnership.namespace(ORIGIN), keychain);
            check(Keychains.INSTANCE.SecKeychainLock(keychain));
            assertThrows(IOException.class, () -> vault.write(new byte[] {1}));
        } finally {
            Keychains.INSTANCE.SecKeychainDelete(keychain);
            MacKeychain.CoreFoundation.INSTANCE.CFRelease(keychain);
        }
    }

    private void assertStored(Pointer keychain, String expected) throws Exception {
        var store = new NativeSessionStore(new MacKeychain(SessionOwnership.namespace(ORIGIN), keychain));
        assertEquals(expected, store.read().refreshToken);
        try (var files = Files.list(scratch.resolve("sessions"))) {
            for (Path file : files.toList()) {
                String text = Files.readString(file);
                assertFalse(text.contains(expected));
                assertFalse(text.contains(DesktopTlsFixture.ACCESS));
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
            ProcessBuilder builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "--enable-native-access=ALL-UNNAMED", "-Duser.home=" + scratch, "-Djava.io.tmpdir=" + scratch,
                    "-cp", System.getProperty("lifeos.desktop.testClasspath"), Probe.class.getName(),
                    scratch.toString(), action).redirectErrorStream(true).redirectOutput(output.toFile());
            builder.environment().keySet().retainAll(java.util.Set.of("__CF_USER_TEXT_ENCODING", "LANG", "PATH"));
            builder.environment().put("HOME", scratch.toString());
            builder.environment().put("CFFIXED_USER_HOME", scratch.toString());
            process = builder.start();
        }

        void await(String marker) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (process.isAlive() && !Files.exists(events.resolve(marker)) && System.nanoTime() < deadline) {
                Thread.sleep(40);
            }
            assertTrue(Files.exists(events.resolve(marker)), () -> action + " missing " + marker + "\n" + output());
        }

        void finish() throws Exception {
            Files.createFile(events.resolve("finish"));
            assertTrue(process.waitFor(20, TimeUnit.SECONDS), () -> action + " did not exit\n" + output());
            assertEquals(0, process.exitValue(), this::output);
            String text = output();
            assertFalse(text.contains(DesktopTlsFixture.ACCESS) || text.contains(DesktopTlsFixture.REFRESH)
                    || text.contains("synthetic-password"), "Probe output contained a credential");
        }

        void crash() throws Exception {
            process.destroyForcibly().waitFor();
            assertFalse(output().contains(DesktopTlsFixture.ACCESS), "Probe output contained a credential");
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
            Path scratch = Path.of(args[0]);
            String action = args[1];
            Path events = scratch.resolve(action);
            var tls = DesktopTlsFixture.exchange(scratch.resolve("tls.sock"),
                    DesktopTlsFixture.context(scratch.resolve("tls.p12"), false));
            var app = new LifeOsDesktopApplication(Duration.ofMillis(250));
            Platform.startup(() -> Platform.setImplicitExit(false));
            Stage stage = fx(() -> {
                var window = new Stage();
                app.start(window, () -> {
                    SessionOwnership ownership = SessionOwnership.acquire(scratch.resolve("sessions"), ORIGIN);
                    try {
                        var reference = new PointerByReference();
                        check(Keychains.INSTANCE.SecKeychainOpen(scratch.resolve("fixture.keychain").toString(), reference));
                        unlock(reference.getValue());
                        var store = new NativeSessionStore(new MacKeychain(SessionOwnership.namespace(ORIGIN), reference.getValue()));
                        return new SessionCoordinator(ownership, store, new IdentityHttpClient(ORIGIN, tls), Clock.systemUTC());
                    } catch (IOException | RuntimeException | LinkageError exception) {
                        ownership.close();
                        throw exception;
                    }
                });
                return window;
            });
            try {
                switch (action) {
                    case "contended" -> await(() -> fx(() -> labelContains(stage, "Another LifeOS instance")));
                    case "signed-out" -> await(() -> fx(() -> stage.getScene().lookup(".password-field") != null));
                    case "register", "logout", "remote-logout" -> {
                        await(() -> fx(() -> stage.getScene().lookup(".password-field") != null));
                        fx(() -> {
                            var scene = stage.getScene();
                            scene.getRoot().lookupAll(".text-field").stream().filter(TextField.class::isInstance)
                                    .map(TextField.class::cast).filter(field -> "Email".equals(field.getPromptText()))
                                    .findFirst().orElseThrow().setText("synthetic@example.test");
                            ((PasswordField) scene.lookup(".password-field")).setText("synthetic-password");
                            if (action.equals("register")) {
                                ((CheckBox) scene.lookup(".check-box")).fire();
                                scene.getRoot().lookupAll(".text-field").stream().filter(TextField.class::isInstance)
                                        .map(TextField.class::cast).filter(field -> "Display name".equals(field.getPromptText()))
                                        .findFirst().orElseThrow().setText("Synthetic Test");
                            }
                            ((Button) scene.lookup(".button")).fire();
                            return null;
                        });
                        awaitWorkspace(stage);
                        if (action.equals("register")) {
                            confirmTask(stage);
                        } else {
                            fx(() -> {
                                button(stage, "Sign out").fire();
                                if (button(stage, "Sign out") != null) throw new AssertionError("Workspace stayed visible");
                                return null;
                            });
                            String expected = action.equals("logout") ? "Signed out." : "Remote logout could not be confirmed";
                            await(() -> fx(() -> labelContains(stage, expected)));
                        }
                    }
                    case "resume" -> {
                        awaitWorkspace(stage);
                        Files.createFile(events.resolve("rendered"));
                        await(() -> fx(() -> labelContains(stage, "Sign in again") || labelContains(stage, "sign in again")));
                        if (fx(() -> button(stage, "Sign out") != null)) throw new AssertionError("Workspace stayed visible");
                        Files.createFile(events.resolve("recovered"));
                    }
                    default -> throw new AssertionError("Unknown journey step");
                }
                if (action.equals("register")) Files.createFile(events.resolve("rendered"));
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

        @SuppressWarnings("unchecked")
        private static void confirmTask(Stage stage) throws Exception {
            fx(() -> {
                var navigation = (ListView<String>) stage.getScene().getRoot().lookupAll(".list-view").stream()
                        .filter(node -> "Primary navigation".equals(node.getAccessibleText()))
                        .findFirst().orElseThrow();
                navigation.getSelectionModel().select("Sessions");
                return null;
            });
            await(() -> fx(() -> button(stage, "Confirm action item") != null && !button(stage, "Confirm action item").isDisabled()));
            Platform.runLater(() -> button(stage, "Confirm action item").fire());
            fillDialog(stage, "Enter the ended session UUID", "de305d54-75b4-431b-adb2-eb6b9e546014");
            fillDialog(stage, "Enter the post-session artifact version", "0");
            fillDialog(stage, "Enter the exact extracted action text", "Synthetic action");
            // Successful confirmation reloads the destination.
            await(() -> fx(() -> labelContains(stage, "Source loaded")));
        }

        private static void fillDialog(Stage stage, String header, String value) throws Exception {
            await(() -> fx(() -> {
                var dialog = Window.getWindows().stream().filter(window -> window != stage && window.isShowing())
                        .map(window -> window.getScene().lookup(".dialog-pane")).filter(DialogPane.class::isInstance)
                        .map(DialogPane.class::cast).filter(pane -> header.equals(pane.getHeaderText()))
                        .findFirst();
                if (dialog.isEmpty()) return false;
                ((TextField) dialog.get().lookup(".text-field")).setText(value);
                ((Button) dialog.get().lookupButton(ButtonType.OK)).fire();
                return true;
            }));
        }

        private static Button button(Stage stage, String text) {
            return stage.getScene().getRoot().lookupAll(".button").stream().filter(Button.class::isInstance)
                    .map(Button.class::cast).filter(button -> text.equals(button.getText())).findFirst().orElse(null);
        }

        private static void awaitWorkspace(Stage stage) throws Exception {
            await(() -> fx(() -> stage.getScene().getRoot().lookupAll(".list-view").stream()
                    .map(node -> (ListView<?>) node).anyMatch(view -> view.getItems().contains("Synthetic workspace record"))));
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

    private static void unlock(Pointer keychain) throws IOException {
        check(Keychains.INSTANCE.SecKeychainUnlock(keychain, KEYCHAIN_PASSWORD.length, KEYCHAIN_PASSWORD, (byte) 1));
    }

    private static void check(int result) throws IOException {
        if (result != 0) throw new IOException("Scratch Keychain operation failed with status " + result);
    }

    interface Keychains extends Library {
        Keychains INSTANCE = Native.load("Security", Keychains.class);
        int SecKeychainCreate(String path, int length, byte[] password, byte prompt, Pointer access, PointerByReference keychain);
        int SecKeychainOpen(String path, PointerByReference keychain);
        int SecKeychainUnlock(Pointer keychain, int length, byte[] password, byte usePassword);
        int SecKeychainLock(Pointer keychain);
        int SecKeychainDelete(Pointer keychain);
    }
}
