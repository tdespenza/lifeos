package com.lifeos.desktop;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Hyperlink;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.PasswordField;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TextField;
import javafx.scene.control.TextInputDialog;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;
import javafx.util.Duration;

/** JavaFX shell for owner-scoped LifeOS workspaces. */
public final class LifeOsDesktopApplication extends Application {
    private static final ObjectMapper JSON = new ObjectMapper();
    // The versioned procedure works for preview builds and remains available after the review branch is removed.
    private static final String CLIENT_GUIDE = "https://github.com/tdespenza/lifeos/blob/"
            + "7c518c235c9dade42af337cc0ee5acef64cbbe44/docs/clients.md";
    private final ExecutorService worker = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("LifeOS session").factory());
    private final Timeline maintenance = new Timeline(new KeyFrame(Duration.seconds(1), event -> maintainSession()));
    private Stage stage;
    private volatile SessionCoordinator session;
    private Workspace workspace;
    private boolean signingOut;
    private boolean stopped;
    private final long pollNanos;
    private final Clock clock;
    private final Consumer<URI> openDocument;
    private TextInputDialog workspaceDialog;

    public LifeOsDesktopApplication() {
        this(java.time.Duration.ofSeconds(30), Clock.systemUTC(), null);
    }

    LifeOsDesktopApplication(java.time.Duration pollInterval, Clock clock, Consumer<URI> openDocument) {
        pollNanos = pollInterval.toNanos();
        this.clock = clock;
        this.openDocument = openDocument == null ? uri -> getHostServices().showDocument(uri.toString()) : openDocument;
    }

    @Override
    public void start(Stage primaryStage) {
        start(primaryStage, () -> {
            ApiOrigin origin;
            try {
                origin = ApiOrigin.parse(System.getenv("LIFEOS_API_BASE_URL"));
            } catch (IllegalArgumentException exception) {
                throw new IOException("Configure LIFEOS_API_BASE_URL as an HTTPS origin.");
            }
            Path directory = Path.of(System.getProperty("user.home"), ".lifeos-desktop");
            SessionOwnership acquired = SessionOwnership.acquire(directory, origin);
            try {
                return new SessionCoordinator(acquired, NativeSessionStore.open(origin),
                        new IdentityHttpClient(origin), clock);
            } catch (IOException | RuntimeException | LinkageError exception) {
                acquired.close();
                throw exception;
            }
        });
    }

    private void start(Stage primaryStage, SessionWork<SessionCoordinator> open) {
        stage = primaryStage;
        stage.setTitle("LifeOS");
        stage.setMinWidth(360);
        stage.setMinHeight(340);
        stage.setOnCloseRequest(event -> {
            if (signingOut) event.consume();
        });
        maintenance.setCycleCount(Timeline.INDEFINITE);
        showWaiting("Checking for a saved LifeOS session…");
        stage.show();
        run(() -> {
            session = open.run();
            return session;
        }, (coordinator, failure) -> {
            if (failure != null) {
                showAuthenticationError(failure.getMessage() + " Restart LifeOS to try again.", null);
                return;
            }
            run(() -> coordinator.resume() ? coordinator.generation() : null, (operation, recovery) -> {
                if (operation != null && coordinator.canDisplay(operation)) {
                    showWorkspace(operation);
                } else if (operation != null || recovery != null) {
                    showRecovery(coordinator.generation(), recovery);
                } else {
                    showAuthentication(null);
                }
            });
        });
    }

    @Override
    public void stop() {
        stopped = true;
        maintenance.stop();
        worker.execute(() -> {
            if (session != null) {
                try {
                    session.close();
                } catch (IOException ignored) {
                    // Process exit also releases the kernel lock.
                }
            }
        });
        worker.shutdown();
    }

    private void showWaiting(String message) {
        Label status = new Label(message);
        status.setFocusTraversable(true);
        VBox waiting = new VBox(status);
        waiting.setAlignment(Pos.CENTER);
        stage.setScene(new Scene(waiting, 760, 480));
        status.requestFocus();
    }

    private void showAuthentication(String message) {
        showAuthentication(message, null, null, null);
    }

    private void showAuthenticationError(String error, Long retryOperation) {
        showAuthentication(null, error, retryOperation, null);
    }

    private void showAuthentication(String message, String error, Long retryOperation, SessionCoordinator.Logout logout) {
        hideWorkspace();
        TextField email = new TextField();
        email.setPromptText("Email");
        email.setAccessibleText("Email address");
        PasswordField password = new PasswordField();
        password.setPromptText("Password");
        password.setAccessibleText("Password");
        TextField displayName = new TextField();
        displayName.setPromptText("Display name");
        displayName.setAccessibleText("Display name");
        displayName.setVisible(false);
        displayName.setManaged(false);
        CheckBox register = new CheckBox("Create an account");
        register.setAccessibleText("Switch between sign in and account registration");
        Label title = new Label("Sign in to LifeOS");
        title.setStyle("-fx-font-size: 24px; -fx-font-weight: bold;");
        Label privacy = new Label("LifeOS keeps access tokens in memory and saves your sign-in in your system credential store.");
        privacy.setWrapText(true);
        Label status = new Label();
        status.setId("authentication-status");
        status.setWrapText(true);
        status.setFocusTraversable(true);
        setAuthenticationStatus(status, error == null ? message : error, error != null);
        Button submit = new Button("Sign in");
        submit.setDefaultButton(true);
        submit.setAccessibleText("Submit authentication request");
        submit.setId("sign-in");
        var busy = new javafx.beans.property.SimpleBooleanProperty(session == null || signingOut);
        submit.disableProperty().bind(busy);
        register.disableProperty().bind(busy);
        Hyperlink capacityGuide = guide("Free a session slot", "session-capacity-guide", "free-a-session-slot");
        capacityGuide.setVisible(false);
        capacityGuide.managedProperty().bind(capacityGuide.visibleProperty());

        register.selectedProperty().addListener((observable, oldValue, selected) -> {
            title.setText(selected ? "Create your LifeOS account" : "Sign in to LifeOS");
            submit.setText(selected ? "Create account" : "Sign in");
            displayName.setVisible(selected);
            displayName.setManaged(selected);
        });
        submit.setOnAction(event -> {
            String emailValue = email.getText().strip();
            String passwordValue = password.getText();
            String displayNameValue = displayName.getText().strip();
            boolean registering = register.isSelected();
            if (emailValue.isBlank() || passwordValue.isBlank() || (registering && displayNameValue.isBlank())) {
                setAuthenticationStatus(status, "Enter the required fields and try again.", true);
                status.requestFocus();
                return;
            }
            password.clear();
            busy.set(true);
            capacityGuide.setVisible(false);
            setAuthenticationStatus(status, "Contacting LifeOS…", false);
            run(() -> {
                session.login(emailValue, passwordValue, displayNameValue, registering);
                return session.generation();
            }, (operation, failure) -> {
                if (failure == null && session.canDisplay(operation)) {
                    showWorkspace(operation);
                } else if (operation != null) {
                    showRecovery(operation, failure);
                } else if (failure instanceof SessionCoordinator.ReferencePending) {
                    showReferenceRecovery();
                } else if (retryOperation != null && !(failure instanceof SessionCoordinator.Unchanged)) {
                    showAuthenticationError(failure.getMessage(), null);
                } else {
                    setAuthenticationStatus(status, failure.getMessage(), true);
                    capacityGuide.setVisible(failure instanceof SessionCoordinator.SessionCapacityReached);
                    busy.set(false);
                    status.requestFocus();
                }
            });
        });

        VBox card = new VBox(12, title, privacy, email, displayName, password, register);
        if (error != null && message != null) {
            Label localResult = new Label(message);
            localResult.setId("local-sign-out-result");
            card.getChildren().add(localResult);
        }
        card.getChildren().add(status);
        card.getChildren().add(capacityGuide);
        if (logout != null && !logout.revoked()) {
            if (logout.sessionId() != null) {
                card.getChildren().add(sessionReference(logout.sessionId(), status, () -> { }));
            }
            card.getChildren().add(logoutGuide());
        }
        card.getChildren().add(submit);
        if (retryOperation != null) {
            Button retry = new Button("Retry saved sign-in");
            retry.setId("retry-session");
            retry.disableProperty().bind(busy);
            retry.setOnAction(event -> {
                busy.set(true);
                setAuthenticationStatus(status, "Checking your saved sign-in…", false);
                run(() -> {
                    session.recover(retryOperation);
                    return retryOperation;
                }, (operation, failure) -> {
                    if (failure == null && session.canDisplay(operation)) {
                        showWorkspace(operation);
                    } else {
                        showRecovery(retryOperation, failure);
                    }
                });
            });
            Button end = new Button("End saved sign-in");
            end.setId("end-saved-sign-in");
            end.disableProperty().bind(busy);
            end.setOnAction(event -> signOut());
            card.getChildren().add(new HBox(12, retry, end));
        }
        showCard(card);
        if (message != null || error != null) status.requestFocus();
    }

    private void hideWorkspace() {
        maintenance.stop();
        workspace = null;
        if (workspaceDialog != null) workspaceDialog.close();
    }

    private void showCard(VBox card) {
        card.setPadding(new Insets(32));
        card.setMaxWidth(460);
        VBox centered = new VBox(card);
        centered.setAlignment(Pos.CENTER);
        centered.setPadding(new Insets(24));
        ScrollPane scroll = new ScrollPane(centered);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        stage.setScene(new Scene(scroll, 760, 480));
    }

    private static void setAuthenticationStatus(Label status, String message, boolean error) {
        status.setText(message == null ? "" : message);
        status.setMinHeight(Region.USE_PREF_SIZE);
        Label indicator = error ? new Label("Error") : null;
        if (indicator != null) indicator.setId("authentication-error");
        status.setGraphic(indicator);
    }

    private static VBox sessionReference(UUID reference, Label status, Runnable onCopied) {
        TextField field = new TextField(reference.toString());
        field.setId("session-reference");
        field.setEditable(false);
        field.setAccessibleText("Session reference");
        Button copy = new Button("Copy session reference");
        copy.setId("copy-session-reference");
        copy.setMinWidth(Region.USE_PREF_SIZE);
        copy.setOnAction(event -> {
            ClipboardContent content = new ClipboardContent();
            content.putString(field.getText());
            if (Clipboard.getSystemClipboard().setContent(content)) {
                onCopied.run();
            } else {
                setAuthenticationStatus(status, "Could not copy the session reference. Try again.", true);
                status.requestFocus();
            }
        });
        return new VBox(8, field, copy);
    }

    private void showWorkspace(long generation) {
        Workspace current = new Workspace(generation);
        workspace = current;
        ListView<String> navigation = new ListView<>(FXCollections.observableArrayList(
                "Home", "Plan", "Calendar", "Money", "Vault", "Assistant", "Sessions", "Settings"));
        navigation.setAccessibleText("Primary navigation");
        navigation.setPrefWidth(150);
        navigation.getSelectionModel().select(0);
        navigation.disableProperty().bind(current.busy);

        Label sessionStatus = new Label("Signed in");
        Button signOut = new Button("Sign out");
        signOut.setAccessibleText("Sign out and revoke this desktop session");
        signOut.setOnAction(event -> signOut());
        HBox top = new HBox(12, sessionStatus, signOut);
        HBox.setHgrow(sessionStatus, Priority.ALWAYS);
        top.setAlignment(Pos.CENTER_RIGHT);
        top.setPadding(new Insets(12, 16, 4, 16));

        BorderPane root = new BorderPane();
        root.setTop(top);
        root.setLeft(navigation);
        root.setCenter(destination("Home", description("Home")));
        navigation.getSelectionModel().selectedItemProperty().addListener((observable, oldValue, selected) -> {
            if (selected != null) root.setCenter(destination(selected, description(selected)));
        });
        BorderPane.setMargin(navigation, new Insets(16, 0, 16, 16));
        root.setPadding(new Insets(8, 24, 24, 8));
        current.scene = new Scene(root, 760, 480);
        stage.setScene(current.scene);
        maintenance.playFromStart();
    }

    private void signOut() {
        var logout = session.beginLogout();
        signingOut = true;
        showAuthentication("Signing out…");
        run(logout::get, (result, failure) -> {
            signingOut = false;
            if (failure == null) showLogoutResult(result);
            else showAuthenticationError("Local sign-out could not be confirmed. Contact your LifeOS administrator.", null);
        });
    }

    private void showLogoutResult(SessionCoordinator.Logout result) {
        if (result.referencePending()) {
            showReferenceRecovery();
            return;
        }
        String local = result.invalidated() ? "Signed out on this desktop." : "Local sign-out could not be confirmed.";
        if (!result.revoked()) {
            String recovery = result.sessionId() != null ? "Use the reference with a trusted HTTPS API client."
                    : "The session reference is unavailable.";
            if (!result.deleted()) {
                recovery += " Restore access to your credential store before signing in again.";
            }
            showAuthentication(local, "Remote sign-out could not be confirmed. " + recovery
                    + " Your LifeOS administrator can help.", null, result);
        } else if (!result.invalidated()) {
            showAuthentication("Remote sign-out confirmed.", local, null, null);
        } else if (!result.deleted()) {
            showAuthentication(local, "LifeOS could not remove the saved credential. "
                    + "Unlock your system credential store or restore access before signing in again.", null, null);
        } else {
            showAuthentication("Signed out.");
        }
    }

    private void showReferenceRecovery() {
        showReferenceRecovery(null);
    }

    private void showReferenceRecovery(UUID reference) {
        hideWorkspace();
        Label title = new Label("Signed out on this desktop.");
        title.setId("local-sign-out-result");
        Label status = new Label();
        status.setId("authentication-status");
        status.setWrapText(true);
        status.setFocusTraversable(true);
        String nextStep = reference == null ? "Unlock your system credential store, then retrieve the session reference."
                : "Copy the reference for remote revocation. It remains available here until you copy or discard it.";
        setAuthenticationStatus(status, "Remote sign-out could not be confirmed. " + nextStep, true);
        var busy = new javafx.beans.property.SimpleBooleanProperty();
        VBox card = new VBox(12, title, status);
        if (reference == null) {
            Button retrieve = new Button("Retrieve session reference");
            retrieve.setId("retrieve-session-reference");
            retrieve.disableProperty().bind(busy);
            retrieve.setOnAction(event -> resolveReference(session::retrieveLogoutReference, this::showReferenceRecovery,
                    status, busy));
            card.getChildren().add(retrieve);
        } else {
            VBox copy = sessionReference(reference, status, () -> resolveReference(
                    () -> session.completeLogoutReference(reference), this::showLogoutResult, status, busy));
            copy.disableProperty().bind(busy);
            card.getChildren().add(copy);
        }
        Button discard = new Button("Discard session reference");
        discard.setId("discard-session-reference");
        discard.disableProperty().bind(busy);
        discard.setOnAction(event -> {
            if (confirmDiscardReference()) {
                resolveReference(() -> session.completeLogoutReference(null), this::showDiscardedReference, status, busy);
            }
        });
        card.getChildren().addAll(discard, logoutGuide());
        showCard(card);
        status.requestFocus();
    }

    private boolean confirmDiscardReference() {
        var discard = new ButtonType("Discard reference", ButtonBar.ButtonData.OK_DONE);
        var dialog = new Alert(Alert.AlertType.CONFIRMATION,
                "This desktop will permanently lose the session reference. The remote session may still be active.",
                ButtonType.CANCEL, discard);
        dialog.initOwner(stage);
        dialog.setTitle("LifeOS");
        dialog.setHeaderText("Discard session reference?");
        ((Button) dialog.getDialogPane().lookupButton(discard)).setDefaultButton(false);
        ((Button) dialog.getDialogPane().lookupButton(ButtonType.CANCEL)).setDefaultButton(true);
        return dialog.showAndWait().filter(discard::equals).isPresent();
    }

    private void showDiscardedReference(SessionCoordinator.Logout result) {
        String status = "Session reference discarded. Remote sign-out remains unconfirmed.";
        if (!result.deleted()) status += " Restore access to your credential store before signing in again.";
        showAuthentication("Signed out on this desktop.", status, null, result);
    }

    private <T> void resolveReference(SessionWork<T> action, Consumer<T> complete, Label status,
            javafx.beans.property.BooleanProperty busy) {
        busy.set(true);
        run(action, (result, failure) -> {
            if (failure == null) {
                complete.accept(result);
            } else {
                setAuthenticationStatus(status, failure.getMessage(), true);
                status.requestFocus();
                busy.set(false);
            }
        });
    }

    private Hyperlink logoutGuide() {
        return guide("Remote sign-out recovery guide", "remote-logout-guide", "remote-logout-recovery");
    }

    private Hyperlink guide(String text, String id, String section) {
        var guide = new Hyperlink(text);
        guide.setId(id);
        URI uri = URI.create(CLIENT_GUIDE + "#" + section);
        guide.setOnAction(event -> openDocument.accept(uri));
        return guide;
    }

    private void maintainSession() {
        Workspace current = workspace;
        if (current == null) return;
        if (!session.canDisplay(current.generation)) {
            if (current.busy.get()) {
                maintenance.stop();
                if (workspaceDialog != null) workspaceDialog.close();
                showWaiting("Checking your saved sign-in…");
            } else {
                showRecovery(current.generation, null);
            }
            return;
        }
        if (current.busy.get() || System.nanoTime() - current.nextCheck < 0) return;
        current.busy.set(true);
        run(() -> {
            session.validateRemotely(current.generation);
            return null;
        }, (ignored, failure) -> {
            current.busy.set(false);
            if (workspace != current) return;
            if (failure != null || !session.canDisplay(current.generation)) {
                showRecovery(current.generation, failure);
            } else {
                current.nextCheck = pollDeadline();
            }
        });
    }

    private void showRecovery(long operation, IOException failure) {
        if (failure instanceof SessionCoordinator.ReferencePending) {
            showReferenceRecovery();
        } else if (session.isGenerationCurrent(operation) || failure instanceof SessionCoordinator.Unchanged) {
            showAuthenticationError(failure == null ? "Access expired. Retry to resume your saved sign-in."
                    : failure.getMessage(), operation);
        } else {
            showAuthenticationError(failure == null ? "Session ended. Sign in again." : failure.getMessage(), null);
        }
    }

    private long pollDeadline() {
        return System.nanoTime() + pollNanos;
    }

    private VBox destination(String titleText, String descriptionText) {
        Label title = new Label(titleText);
        title.setStyle("-fx-font-size: 24px; -fx-font-weight: bold;");
        Label description = new Label(descriptionText);
        description.setWrapText(true);
        Label status = new Label("Loading bounded owner-scoped data…");
        status.setId("destination-status");
        status.setWrapText(true);
        status.setFocusTraversable(true);
        ListView<String> records = new ListView<>();
        records.setAccessibleText(titleText + " owner-scoped records");
        records.setPlaceholder(new Label("No owner-scoped records returned."));
        Button refresh = new Button("Refresh");
        refresh.disableProperty().bind(workspace.busy);
        refresh.setAccessibleText("Refresh " + titleText + " records");
        refresh.setOnAction(event -> loadDestination(titleText, records, status));
        HBox heading = new HBox(12, title, refresh);
        if ("Sessions".equals(titleText)) {
            Button confirmAction = new Button("Confirm action item");
            confirmAction.disableProperty().bind(workspace.busy);
            confirmAction.setAccessibleText("Confirm a session action item as a task");
            confirmAction.setOnAction(event -> confirmSessionTask(records, status));
            heading.getChildren().add(confirmAction);
        }
        HBox.setHgrow(title, Priority.ALWAYS);
        VBox content = new VBox(12, heading, description, status, records);
        content.setPadding(new Insets(24));
        VBox.setVgrow(records, Priority.ALWAYS);
        loadDestination(titleText, records, status);
        return content;
    }

    private void loadDestination(String title, ListView<String> records, Label status) {
        String path = switch (title) {
            case "Home" -> "/api/v1/analytics/dashboard?periodDays=30";
            case "Plan" -> "/api/v1/tasks?limit=30";
            case "Calendar" -> "/api/v1/calendar/events?limit=30";
            case "Money" -> "/api/v1/finance/transactions?page=0&pageSize=30";
            case "Vault" -> "/api/v1/documents/search?q=lifeos&pageSize=20";
            case "Sessions" -> "/api/v1/media/sessions?limit=30";
            default -> null;
        };
        if (path == null) {
            status.setText("Ready · use the bounded authenticated API for this surface");
            records.getItems().setAll("No private records loaded yet");
            return;
        }
        status.setText("Loading bounded owner-scoped data…");
        protectedRequest(workspace, path, "GET", null, Map.of(), (response, failure) -> {
            if (failure != null || response.status() < 200 || response.status() >= 300) {
                status.setText("Source unavailable · no private data was shown");
                records.getItems().clear();
                return;
            }
            records.getItems().setAll(summarizeRecords(response.body()));
            status.setText("Source loaded · bounded owner-scoped read");
        });
    }

    private void confirmSessionTask(ListView<String> records, Label status) {
        Workspace current = workspace;
        var session = ask("Enter the ended session UUID", "Session ID:", "");
        if (session.isEmpty() || session.get().isBlank()) return;
        final UUID sessionId;
        try {
            sessionId = UUID.fromString(session.get().strip());
        } catch (IllegalArgumentException exception) {
            status.setText("Enter a valid session UUID.");
            return;
        }
        var version = ask("Enter the post-session artifact version", "Artifact version:", "0");
        if (version.isEmpty() || !version.get().matches("\\d+")) return;
        var action = ask("Enter the exact extracted action text", "Action item:", "");
        if (action.isEmpty() || action.get().isBlank() || workspace != current) return;
        if (current.busy.get()) {
            status.setText("A session check is in progress. Confirm the action item again when it finishes.");
            status.requestFocus();
            return;
        }
        String body = JSON.createObjectNode().put("actionItem", action.get().strip())
                .put("priority", 3).putNull("dueAt").toString();
        status.setText("Confirming action item…");
        protectedRequest(current, "/api/v1/media/sessions/" + sessionId + "/post-session/tasks", "POST", body,
                Map.of("Idempotency-Key", "desktop-" + UUID.randomUUID(), "If-Match", "\"" + version.get() + "\""),
                (response, failure) -> {
                    if (failure != null || response.status() < 200 || response.status() >= 300) {
                        status.setText("The action item could not be confirmed. Check your tasks before retrying.");
                        return;
                    }
                    status.setText("Follow-up task created.");
                    loadDestination("Sessions", records, status);
                });
    }

    private Optional<String> ask(String prompt, String label, String initialValue) {
        TextInputDialog dialog = new TextInputDialog(initialValue);
        dialog.initOwner(stage);
        dialog.setTitle("Confirm action item");
        dialog.setHeaderText(prompt);
        dialog.setContentText(label);
        workspaceDialog = dialog;
        try {
            return dialog.showAndWait();
        } finally {
            workspaceDialog = null;
        }
    }

    private void protectedRequest(Workspace current, String path, String method, String body,
            Map<String, String> headers, BiConsumer<SessionCoordinator.Result, String> complete) {
        if (!session.canDisplay(current.generation)) {
            maintainSession();
            return;
        }
        current.busy.set(true);
        run(() -> session.request(current.generation, path, method, body, headers), (result, failure) -> {
            current.busy.set(false);
            if (workspace != current) return;
            if (!session.canDisplay(current.generation)) {
                showRecovery(current.generation, failure);
                return;
            }
            if (stage.getScene() != current.scene) {
                stage.setScene(current.scene);
                maintenance.playFromStart();
            }
            complete.accept(result, failure == null ? null : failure.getMessage());
            maintainSession();
        });
    }

    private <T> void run(SessionWork<T> work, BiConsumer<T, IOException> complete) {
        worker.execute(() -> {
            T value;
            IOException error;
            try {
                value = work.run();
                error = null;
            } catch (IOException exception) {
                value = null;
                error = exception;
            } catch (RuntimeException | LinkageError exception) {
                value = null;
                error = new IOException("The desktop session is unavailable. Check system credential storage and try again.");
            }
            T result = value;
            IOException failure = error;
            Platform.runLater(() -> {
                if (!stopped) complete.accept(result, failure);
            });
        });
    }

    interface SessionWork<T> {
        T run() throws IOException;
    }

    private final class Workspace {
        private final long generation;
        private final javafx.beans.property.BooleanProperty busy = new javafx.beans.property.SimpleBooleanProperty();
        private long nextCheck = pollDeadline();
        private Scene scene;

        private Workspace(long generation) {
            this.generation = generation;
        }
    }

    private static java.util.List<String> summarizeRecords(String responseBody) {
        String body = responseBody == null ? "" : responseBody;
        java.util.List<String> values = new java.util.ArrayList<>();
        Matcher matcher = Pattern.compile("\\\"(?:title|name|key|category|subject)\\\"\\s*:\\s*\\\"([^\\\"]{1,160})\\\"").matcher(body);
        while (matcher.find() && values.size() < 30) {
            values.add(matcher.group(1));
        }
        if (values.isEmpty() && !body.isBlank()) {
            values.add("Source returned a bounded response");
        }
        return values;
    }

    private static String description(String destination) {
        return switch (destination) {
            case "Home" -> "Priorities, reminders, and measured signals.";
            case "Plan" -> "Tasks, goals, habits, routines, and milestones.";
            case "Calendar" -> "Events, focus blocks, conflicts, and reminders.";
            case "Money" -> "Budgets, transactions, insights, and forecasts.";
            case "Vault" -> "Private documents, search, and proof status.";
            case "Assistant" -> "Grounded answers and confirmed actions.";
            case "Sessions" -> "Scheduled sessions, timers, and recordings.";
            case "Settings" -> "Profile, privacy, AI preferences, and devices.";
            default -> "Destination unavailable.";
        };
    }

}
