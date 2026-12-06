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
import java.lang.reflect.Proxy;
import java.net.URI;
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
import java.util.function.Predicate;
import javafx.application.Platform;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ButtonType;
import javafx.scene.control.DialogPane;
import javafx.scene.control.Hyperlink;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.PasswordField;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TextField;
import javafx.scene.input.Clipboard;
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
    private static final URI CLIENT_GUIDE = URI.create("https://github.com/tdespenza/lifeos/blob/"
            + "7c518c235c9dade42af337cc0ee5acef64cbbe44/docs/clients.md");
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
        Pointer keychain = createKeychain(keychainPath);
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
                bootAndExit("second-instance");
                first.crash();
            }
            assertStored(keychain, DesktopTlsFixture.REFRESH);

            fixture.closeBeforeTls = true;
            try (var resumed = new Run("resume")) {
                resumed.await("startup-offline");
                assertEquals(0, fixture.refreshes.get());
                assertStored(keychain, DesktopTlsFixture.REFRESH);
                fixture.closeBeforeTls = false;
                resumed.signal("startup-online");
                resumed.await("rendered");
                assertEquals(1, fixture.logins.get());
                assertEquals(1, fixture.refreshes.get());
                assertStored(keychain, DesktopTlsFixture.ROTATED);
                fixture.unavailable = true;
                resumed.await("failed-alternate");
                assertEquals(1, fixture.rejectedLogins.get());
                assertEquals(1, fixture.rejectedRegistrations.get());
                assertEquals(1, fixture.logins.get());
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
            bootAndExit("logout-delete-fails");
            assertEquals(2, fixture.revokes.get());
            assertStored(keychain, DesktopTlsFixture.REFRESH);
            int logins = fixture.logins.get();
            fixture.atCapacity = true;
            bootAndExit("capacity");
            assertEquals(1, fixture.capacityRejections.get());
            assertEquals(logins, fixture.logins.get());
            assertEquals(2, fixture.revokes.get());
            fixture.atCapacity = false;
            fixture.failRevoke = true;
            bootAndExit("remote-logout");
            assertEquals(3, fixture.revokes.get(), "Only targeted recovery should revoke the session");
            assertEquals(0, fixture.bulkRevokes.get());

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
            bootAndExit("save");
            fixture.closeBeforeTls = true;
            bootAndExit("end-saved");
            int requests = fixture.requests.get();
            fixture.closeBeforeTls = false;
            bootAndExit("signed-out");
            assertEquals(requests, fixture.requests.get());
            assertNull(new NativeSessionStore(new MacKeychain(SessionOwnership.namespace(ORIGIN), keychain)).read());

            fixture.refreshExpired = false;
            Path emptyPath = scratch.resolve("empty.keychain");
            Pointer empty = createKeychain(emptyPath);
            try {
                check(Keychains.INSTANCE.SecKeychainLock(empty));
                requests = fixture.requests.get();
                try (var startup = new Run("empty-locked", emptyPath)) {
                    startup.finish();
                }
                assertEquals(requests, fixture.requests.get(), "Empty locked storage should block sign-in and registration");
            } finally {
                Keychains.INSTANCE.SecKeychainDelete(empty);
                MacKeychain.CoreFoundation.INSTANCE.CFRelease(empty);
            }

            Path lockedPath = scratch.resolve("locked.keychain");
            Pointer locked = createKeychain(lockedPath);
            try {
                try (var save = new Run("save-for-locked-startup", lockedPath)) {
                    save.finish();
                }
                check(Keychains.INSTANCE.SecKeychainLock(locked));
                requests = fixture.requests.get();
                try (var startup = new Run("locked-startup", lockedPath)) {
                    startup.finish();
                }
                check(Keychains.INSTANCE.SecKeychainUnlock(locked, KEYCHAIN_PASSWORD.length, KEYCHAIN_PASSWORD, (byte) 1));
                try (var preview = new Run("reference-preview", lockedPath)) {
                    preview.finish();
                }
                try (var reopened = new Run("locked-reopen", lockedPath)) {
                    reopened.finish();
                }
                assertEquals(requests, fixture.requests.get(), "Locked storage should block authentication");
                assertNull(new NativeSessionStore(new MacKeychain(SessionOwnership.namespace(ORIGIN), locked)).read());
                assertProfileRedacted();
                try (var save = new Run("save-for-discard", lockedPath)) {
                    save.finish();
                }
                check(Keychains.INSTANCE.SecKeychainLock(locked));
                try (var discard = new Run("locked-discard", lockedPath)) {
                    discard.finish();
                }
                check(Keychains.INSTANCE.SecKeychainUnlock(locked, KEYCHAIN_PASSWORD.length, KEYCHAIN_PASSWORD, (byte) 1));
                try (var reopened = new Run("signed-out-after-discard", lockedPath)) {
                    reopened.finish();
                }
            } finally {
                Keychains.INSTANCE.SecKeychainDelete(locked);
                MacKeychain.CoreFoundation.INSTANCE.CFRelease(locked);
            }
            bootAndExit("vault-failure");
        } finally {
            Keychains.INSTANCE.SecKeychainDelete(keychain);
            MacKeychain.CoreFoundation.INSTANCE.CFRelease(keychain);
            Files.deleteIfExists(socket);
            Files.deleteIfExists(socketDirectory);
        }
    }

    private static Pointer createKeychain(Path path) throws IOException {
        var reference = new PointerByReference();
        check(Keychains.INSTANCE.SecKeychainCreate(path.toString(), KEYCHAIN_PASSWORD.length,
                KEYCHAIN_PASSWORD, (byte) 0, null, reference));
        return reference.getValue();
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
        assertProfileRedacted();
    }

    private void assertProfileRedacted() throws IOException {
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
            this(action, scratch.resolve("fixture.keychain"));
        }

        Run(String action, Path keychain) throws IOException {
            this.action = action;
            events = Files.createDirectory(scratch.resolve(action));
            output = events.resolve("output");
            Path profile = scratch.resolve(action.equals("empty-locked") ? "empty-profile" : "profile");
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
            builder.environment().put("LIFEOS_FIXTURE_KEYCHAIN", keychain.toString());
            if (action.equals("logout-delete-fails")) builder.environment().put("LIFEOS_FIXTURE_FAIL_DELETE", "1");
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
                    DesktopTlsFixture.ROTATED, DesktopTlsFixture.SESSION, DesktopTlsFixture.RECOVERY_ACCESS,
                    DesktopTlsFixture.OTHER_SESSION, DesktopTlsFixture.RECOVERY_SESSION, "synthetic-password"}) {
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
            var openedDocument = new AtomicReference<URI>();
            var app = new LifeOsDesktopApplication(Duration.ofMillis(250), clock, openedDocument::set);
            Platform.startup(() -> Platform.setImplicitExit(false));
            Stage stage = fx(() -> {
                var window = new Stage();
                app.start(window);
                return window;
            });
            try {
                switch (action) {
                    case "resume", "end-saved", "signed-out", "locked-startup", "empty-locked", "locked-reopen",
                            "reference-preview", "second-instance", "locked-discard", "signed-out-after-discard" -> { }
                    default -> signIn(stage, action.equals("register"), "synthetic-password");
                }
                switch (action) {
                    case "untrusted", "wrong-host" -> {
                        awaitAuthentication(stage, false, true);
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
                    case "save", "save-for-locked-startup", "save-for-discard" -> awaitWorkspace(stage);
                    case "signed-out", "signed-out-after-discard" -> awaitAuthentication(stage, false, false);
                    case "second-instance" -> await(() -> fx(() -> {
                        var scene = stage.getScene();
                        return scene.lookup("#authentication-status") instanceof Label status
                                && status.getText().contains("Return to that window")
                                && !usableButton(scene, "#sign-in");
                    }));
                    case "capacity" -> {
                        awaitAuthentication(stage, false, true);
                        if (!fx(() -> {
                            String status = ((Label) stage.getScene().lookup("#authentication-status")).getText();
                            return status.contains("another session") && status.contains("access token")
                                    && status.contains("revocation is confirmed") && status.contains("expires")
                                    && status.contains("administrator");
                        })) throw new AssertionError("Session capacity did not explain how to free a slot or get help");
                        verifyGuide(stage, "#session-capacity-guide", "free-a-session-slot", openedDocument);
                    }
                    case "end-saved" -> {
                        awaitAuthentication(stage, true, true);
                        fx(() -> {
                            ((Button) stage.getScene().lookup("#end-saved-sign-in")).fire();
                            return null;
                        });
                        awaitAuthentication(stage, false, true);
                        copySessionReference(stage);
                    }
                    case "locked-startup", "empty-locked" -> {
                        boolean hasSaved = action.equals("locked-startup");
                        awaitAuthentication(stage, hasSaved, true);
                        assertStoreGuidance(stage);
                        signIn(stage, false, "synthetic-password");
                        awaitAuthentication(stage, hasSaved, true);
                        assertStoreGuidance(stage);
                        if (hasSaved) {
                            fire(stage, "#end-saved-sign-in");
                            awaitDeferredReference(stage);
                            fire(stage, "#retrieve-session-reference");
                            await(() -> fx(() -> usableButton(stage.getScene(), "#retrieve-session-reference")));
                            assertStoreGuidance(stage);
                        } else {
                            signIn(stage, true, "synthetic-password");
                            awaitAuthentication(stage, false, true);
                            assertStoreGuidance(stage);
                        }
                    }
                    case "locked-reopen", "reference-preview" -> {
                        awaitDeferredReference(stage);
                        verifyGuide(stage, "#remote-logout-guide", "remote-logout-recovery", openedDocument);
                        if (action.equals("reference-preview")) {
                            resolveDiscardDialog(stage, false);
                            awaitDeferredReference(stage);
                        }
                        fire(stage, "#retrieve-session-reference");
                        await(() -> fx(() -> usableButton(stage.getScene(), "#copy-session-reference")));
                        if (action.equals("locked-reopen")) {
                            verifyNarrowRecovery(stage);
                            copySessionReference(stage);
                            awaitAuthentication(stage, false, true);
                        } else {
                            fx(() -> {
                                var copy = (Button) stage.getScene().lookup("#copy-session-reference");
                                if (copyOnLocalClipboard(copy, false) != null
                                        || stage.getScene().lookup("#sign-in") != null
                                        || !usableButton(stage.getScene(), "#copy-session-reference")) {
                                    throw new AssertionError("Failed copy must leave recovery available");
                                }
                                return null;
                            });
                        }
                    }
                    case "locked-discard" -> {
                        awaitAuthentication(stage, true, true);
                        fire(stage, "#end-saved-sign-in");
                        awaitDeferredReference(stage);
                        resolveDiscardDialog(stage, true);
                        awaitAuthentication(stage, false, true);
                    }
                    case "logout", "remote-logout", "logout-delete-fails" -> {
                        awaitWorkspace(stage);
                        fx(() -> {
                            button(stage, "Sign out").fire();
                            if (protectedRecordVisible(stage)) {
                                throw new AssertionError("Protected data stayed visible during logout");
                            }
                            return null;
                        });
                        boolean remoteFailed = action.equals("remote-logout");
                        boolean deleteFailed = action.equals("logout-delete-fails");
                        awaitAuthentication(stage, false, remoteFailed || deleteFailed);
                        if (remoteFailed) verifyTargetedRevocation(copySessionReference(stage));
                        if (deleteFailed) assertStoreGuidance(stage);
                    }
                    case "resume", "expiry" -> {
                        if (action.equals("resume")) {
                            awaitAuthentication(stage, true, true);
                            Files.createFile(events.resolve("startup-offline"));
                            await(() -> Files.exists(events.resolve("startup-online")));
                            retry(stage);
                        }
                        awaitWorkspace(stage);
                        Files.createFile(events.resolve("rendered"));
                        if (action.equals("expiry")) instant.updateAndGet(now -> now.plusSeconds(301));
                        awaitAuthentication(stage, true, true);
                        if (action.equals("expiry")) {
                            Files.createFile(events.resolve("retry"));
                            await(() -> Files.exists(events.resolve("offline")));
                            retry(stage);
                            awaitAuthentication(stage, true, true);
                            Files.createFile(events.resolve("offline-retry"));
                            await(() -> Files.exists(events.resolve("rate-limit")));
                            retry(stage);
                            awaitAuthentication(stage, true, true);
                            Files.createFile(events.resolve("rate-limited"));
                        } else {
                            signIn(stage, false, "synthetic-bad-password");
                            awaitAuthentication(stage, true, true);
                            signIn(stage, true, "synthetic-password");
                            awaitAuthentication(stage, true, true);
                            Files.createFile(events.resolve("failed-alternate"));
                        }
                        await(() -> Files.exists(events.resolve("healthy")));
                        retry(stage);
                        awaitWorkspace(stage);
                        if (action.equals("resume")) {
                            selectSessions(stage);
                            startConfirmation(stage);
                            fx(() -> {
                                var dialog = findDialog(stage, "Enter the exact extracted action text").orElseThrow();
                                ((TextField) dialog.lookup(".text-field")).setText("Synthetic protected action draft");
                                return null;
                            });
                        }
                        Files.createFile(events.resolve("restored"));
                        if (action.equals("expiry")) {
                            await(() -> Files.exists(events.resolve("expired")));
                            instant.updateAndGet(now -> now.plusSeconds(3601));
                            awaitAuthentication(stage, true, true);
                            retry(stage);
                        }
                        awaitAuthentication(stage, false, true);
                        if (fx(() -> findDialog(stage, "Enter the exact extracted action text").isPresent())) {
                            throw new AssertionError("Protected action dialog stayed open after revocation");
                        }
                        Files.createFile(events.resolve("recovered"));
                    }
                    case "vault-failure" -> {
                        awaitWorkspace(stage);
                        var reference = new PointerByReference();
                        check(MacKeychain.Security.INSTANCE.SecKeychainCopyDefault(reference));
                        try {
                            check(Keychains.INSTANCE.SecKeychainLock(reference.getValue()));
                            awaitAuthentication(stage, false, true);
                            assertStoreGuidance(stage);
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

        private static void awaitAuthentication(Stage stage, boolean canRetry, boolean error) throws InterruptedException {
            await(() -> fx(() -> {
                var scene = stage.getScene();
                return !protectedRecordVisible(stage)
                        && scene.lookup("#authentication-status") instanceof Label status
                        && visible(status) && (!error || !status.getText().isBlank())
                        && (status.getGraphic() instanceof Label indicator && visible(indicator)
                                && !indicator.getText().isBlank()) == error
                        && usableButton(scene, "#sign-in")
                        && usableButton(scene, "#retry-session") == canRetry
                        && usableButton(scene, "#end-saved-sign-in") == canRetry;
            }));
        }

        private static boolean usableButton(javafx.scene.Scene scene, String selector) {
            return scene.lookup(selector) instanceof Button button && visible(button) && !button.isDisabled();
        }

        private static void fire(Stage stage, String selector) {
            fx(() -> {
                ((Button) stage.getScene().lookup(selector)).fire();
                return null;
            });
        }

        private static void awaitDeferredReference(Stage stage) throws InterruptedException {
            await(() -> fx(() -> {
                var scene = stage.getScene();
                return !protectedRecordVisible(stage) && usableButton(scene, "#retrieve-session-reference")
                        && usableButton(scene, "#discard-session-reference")
                        && scene.lookup("#copy-session-reference") == null && scene.lookup("#sign-in") == null
                        && scene.lookup(".check-box") == null;
            }));
        }

        private static void verifyGuide(Stage stage, String selector, String section, AtomicReference<URI> opened) {
            fx(() -> {
                if (!(stage.getScene().lookup(selector) instanceof Hyperlink guide) || !visible(guide)) {
                    throw new AssertionError("Recovery guide link must be visible");
                }
                opened.set(null);
                guide.fire();
                if (!URI.create(CLIENT_GUIDE + "#" + section).equals(opened.get())) {
                    throw new AssertionError("The recovery guide did not open the documented procedure");
                }
                return null;
            });
        }

        private static void verifyNarrowRecovery(Stage stage) throws InterruptedException {
            fx(() -> {
                stage.setWidth(360);
                stage.setHeight(340);
                return null;
            });
            await(() -> fx(() -> {
                var scene = stage.getScene();
                if (scene.getWidth() > 365 || !(scene.getRoot() instanceof ScrollPane scroll)) return false;
                var copy = (Button) scene.lookup("#copy-session-reference");
                var status = (Label) scene.lookup("#authentication-status");
                return scroll.getContent().getBoundsInLocal().getHeight() > scroll.getViewportBounds().getHeight()
                        && copy.getWidth() >= copy.prefWidth(-1) && status.getHeight() >= status.prefHeight(status.getWidth());
            }));
        }

        private static void resolveDiscardDialog(Stage stage, boolean discard) throws InterruptedException {
            Platform.runLater(() -> ((Button) stage.getScene().lookup("#discard-session-reference")).fire());
            await(() -> fx(() -> {
                var pane = findDialog(stage, dialog -> dialog.getButtonTypes().contains(ButtonType.CANCEL));
                if (pane.isEmpty()) return false;
                ButtonType choice = discard ? pane.get().getButtonTypes().stream()
                        .filter(type -> type.getButtonData() == ButtonBar.ButtonData.OK_DONE).findFirst().orElseThrow()
                        : ButtonType.CANCEL;
                ((Button) pane.get().lookupButton(choice)).fire();
                return true;
            }));
        }

        private static void assertStoreGuidance(Stage stage) {
            boolean actionable = fx(() -> {
                Label status = (Label) stage.getScene().lookup("#authentication-status");
                String text = status.getText().toLowerCase(java.util.Locale.ROOT);
                return text.contains("unlock") && text.contains("credential stor");
            });
            if (!actionable) throw new AssertionError("Credential storage error did not identify an unlock action");
        }

        private static java.util.UUID copySessionReference(Stage stage) {
            return fx(() -> {
                var scene = stage.getScene();
                if (!(scene.lookup("#local-sign-out-result") instanceof Label local)
                        || !visible(local) || local.getText().isBlank()
                        || !(scene.lookup("#copy-session-reference") instanceof Button copy)
                        || !visible(copy) || copy.isDisabled()
                        || !(scene.lookup("#remote-logout-guide") instanceof javafx.scene.control.Hyperlink guide)
                        || !visible(guide) || guide.getOnAction() == null
                        || !(scene.lookup("#session-reference") instanceof TextField field)
                        || !visible(field) || field.isEditable()) {
                    throw new AssertionError("Local sign-out result and copyable recovery reference must be visible");
                }
                String copied = copyOnLocalClipboard(copy, true);
                if (!DesktopTlsFixture.SESSION.equals(copied) || !field.getText().equals(copied)) {
                    throw new AssertionError("Copy did not put the signed-out session reference on the clipboard");
                }
                return java.util.UUID.fromString(copied);
            });
        }

        private static String copyOnLocalClipboard(Button copy, boolean allowWrite) throws ReflectiveOperationException {
            // Route the production handler through JavaFX's in-process clipboard without touching the user's pasteboard.
            var system = Clipboard.class.getDeclaredField("systemClipboard");
            var local = Clipboard.class.getDeclaredMethod("getLocalClipboardImpl");
            system.setAccessible(true);
            local.setAccessible(true);
            Object previous = system.get(null);
            system.set(null, local.invoke(null));
            try {
                Clipboard clipboard = Clipboard.getSystemClipboard();
                clipboard.clear();
                var peer = Clipboard.class.getDeclaredField("peer");
                peer.setAccessible(true);
                Object original = peer.get(clipboard);
                if (!allowWrite) {
                    Class<?> type = peer.getType();
                    peer.set(clipboard, Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                            (proxy, method, args) -> method.getName().equals("putContent") ? false : method.invoke(original, args)));
                }
                try {
                    copy.fire();
                    return clipboard.getString();
                } finally {
                    peer.set(clipboard, original);
                }
            } finally {
                system.set(null, previous);
            }
        }

        private static void verifyTargetedRevocation(java.util.UUID reference) throws IOException {
            var identity = new IdentityHttpClient(ORIGIN);
            assertListedSessions(identity, reference, false);
            identity.revoke(reference, DesktopTlsFixture.RECOVERY_ACCESS);
            assertListedSessions(identity, reference, true);
        }

        private static void assertListedSessions(IdentityHttpClient identity, java.util.UUID reference, boolean revoked)
                throws IOException {
            var result = identity.request("/api/v1/auth/sessions", "GET", null, java.util.Map.of(),
                    DesktopTlsFixture.RECOVERY_ACCESS);
            var sessions = new com.fasterxml.jackson.databind.ObjectMapper().readTree(result.body()).path("sessions");
            var target = sessions.get(0);
            var other = sessions.get(1);
            var caller = sessions.get(2);
            if (result.status() != 200 || sessions.size() != 3 || !reference.toString().equals(target.path("sessionId").asText())
                    || target.path("revoked").asBoolean() != revoked || !DesktopTlsFixture.OTHER_SESSION.equals(other.path("sessionId").asText())
                    || other.path("revoked").asBoolean() || other.path("current").asBoolean()
                    || !target.path("deviceLabel").equals(other.path("deviceLabel"))
                    || !DesktopTlsFixture.RECOVERY_SESSION.equals(caller.path("sessionId").asText())
                    || !caller.path("current").asBoolean()) {
                throw new AssertionError("Account recovery did not isolate the referenced session");
            }
        }

        private static void confirmTask(Stage stage, Path events) throws Exception {
            selectSessions(stage);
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

        @SuppressWarnings("unchecked")
        private static void selectSessions(Stage stage) {
            fx(() -> {
                var navigation = (ListView<String>) stage.getScene().getRoot().lookupAll(".list-view").stream()
                        .filter(node -> "Primary navigation".equals(node.getAccessibleText()))
                        .findFirst().orElseThrow();
                navigation.getSelectionModel().select("Sessions");
                return null;
            });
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
            return findDialog(stage, pane -> header.equals(pane.getHeaderText()));
        }

        private static java.util.Optional<DialogPane> findDialog(Stage stage, Predicate<DialogPane> matches) {
            return Window.getWindows().stream().filter(window -> window != stage && window.isShowing())
                    .map(window -> window.getScene().lookup(".dialog-pane")).filter(DialogPane.class::isInstance)
                    .map(DialogPane.class::cast).filter(matches).findFirst();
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
        int SecKeychainUnlock(Pointer keychain, int length, byte[] password, byte usePassword);
        int SecKeychainDelete(Pointer keychain);
    }
}
