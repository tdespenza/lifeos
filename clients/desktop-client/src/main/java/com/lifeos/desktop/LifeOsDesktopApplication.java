package com.lifeos.desktop;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiConsumer;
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
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.PasswordField;
import javafx.scene.control.TextField;
import javafx.scene.control.TextInputDialog;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;
import javafx.util.Duration;

/** JavaFX shell for owner-scoped LifeOS workspaces. */
public final class LifeOsDesktopApplication extends Application {
    private static final ObjectMapper JSON = new ObjectMapper();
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
    private TextInputDialog workspaceDialog;

    public LifeOsDesktopApplication() {
        this(java.time.Duration.ofSeconds(30), Clock.systemUTC());
    }

    LifeOsDesktopApplication(java.time.Duration pollInterval, Clock clock) {
        pollNanos = pollInterval.toNanos();
        this.clock = clock;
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
                showAuthentication(failure.getMessage() + " Restart LifeOS to try again.");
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

    private Label showAuthentication(String message) {
        return showAuthentication(message, null);
    }

    private Label showAuthentication(String message, Long retryOperation) {
        maintenance.stop();
        workspace = null;
        if (workspaceDialog != null) workspaceDialog.close();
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
        Label status = new Label(message == null ? "" : message);
        status.setId("authentication-status");
        status.setWrapText(true);
        status.setFocusTraversable(true);
        Button submit = new Button("Sign in");
        submit.setDefaultButton(true);
        submit.setAccessibleText("Submit authentication request");
        submit.setId("sign-in");
        var busy = new javafx.beans.property.SimpleBooleanProperty(session == null || signingOut);
        submit.disableProperty().bind(busy);
        register.disableProperty().bind(busy);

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
                status.setText("Enter the required fields and try again.");
                status.requestFocus();
                return;
            }
            password.clear();
            busy.set(true);
            status.setText("Contacting LifeOS…");
            run(() -> {
                session.login(emailValue, passwordValue, displayNameValue, registering);
                return session.generation();
            }, (operation, failure) -> {
                if (failure == null && session.canDisplay(operation)) {
                    showWorkspace(operation);
                } else if (operation != null) {
                    showRecovery(operation, failure);
                } else if (retryOperation != null && !(failure instanceof SessionCoordinator.Unchanged)) {
                    showAuthentication(failure.getMessage());
                } else {
                    status.setText(failure.getMessage());
                    busy.set(false);
                    status.requestFocus();
                }
            });
        });

        VBox card = new VBox(12, title, privacy, email, displayName, password, register, status, submit);
        if (retryOperation != null) {
            Button retry = new Button("Retry saved sign-in");
            retry.setId("retry-session");
            retry.disableProperty().bind(busy);
            retry.setOnAction(event -> {
                busy.set(true);
                status.setText("Checking your saved sign-in…");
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
            card.getChildren().add(retry);
        }
        card.setPadding(new Insets(32));
        card.setMaxWidth(460);
        VBox centered = new VBox(card);
        centered.setAlignment(Pos.CENTER);
        centered.setPadding(new Insets(24));
        stage.setScene(new Scene(centered, 760, 480));
        if (message != null) status.requestFocus();
        return status;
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
            if (failure != null || !result.invalidated()) {
                showAuthentication("Local logout could not be confirmed. Contact your LifeOS administrator for help revoking this desktop session.");
            } else if (!result.revoked()) {
                showAuthentication("Signed out on this desktop. Remote logout could not be confirmed. "
                        + "Contact your LifeOS administrator for help revoking this desktop session.")
                        .getStyleClass().add("remote-revocation-failure");
            } else if (!result.deleted()) {
                showAuthentication("Signed out. Unlock your system credential store before signing in again.");
            } else {
                showAuthentication("Signed out.");
            }
        });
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
        if (session.isGenerationCurrent(operation) || failure instanceof SessionCoordinator.Unchanged) {
            showAuthentication(failure == null ? "Access expired. Retry to resume your saved sign-in."
                    : failure.getMessage(), operation);
        } else {
            showAuthentication(failure == null ? "Session ended. Sign in again." : failure.getMessage());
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
