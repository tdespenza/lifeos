package com.lifeos.assistant.audit;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Immutable audit metadata for one assistant decision.
 *
 * <p>Prompt text, output text, bearer tokens, account profile data, and source addresses are not
 * columns. Client addresses are represented only by keyed digests.
 */
@Entity
@Table(name = "assistant_request_audit_event")
public class AssistantRequestAuditEvent {

    private static final int CURRENT_COMMITMENT_VERSION = 2;
    private static final Pattern IDENTIFIER = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9._:/-]*");

    @Id
    private UUID id;

    @Column(name = "conversation_id", updatable = false)
    private UUID conversationId;

    @Column(name = "owner_account_id", updatable = false)
    private UUID ownerAccountId;

    @Enumerated(EnumType.STRING)
    @Column(name = "request_kind", nullable = false, updatable = false, length = 32)
    private AssistantAuditRequestKind requestKind;

    @Enumerated(EnumType.STRING)
    @Column(name = "outcome", nullable = false, updatable = false, length = 32)
    private AssistantAuditOutcome outcome;

    @Column(name = "prompt_template_id", nullable = false, updatable = false, length = 64)
    private String promptTemplateId;

    @Column(name = "input_fingerprint", updatable = false, length = 64)
    private String inputFingerprint;

    @Column(name = "input_characters", nullable = false, updatable = false)
    private int inputCharacters;

    @Column(name = "estimated_input_tokens", nullable = false, updatable = false)
    private int estimatedInputTokens;

    @Column(name = "requested_output_tokens", nullable = false, updatable = false)
    private int requestedOutputTokens;

    @Column(name = "retrieved_context_ids", nullable = false, updatable = false, length = 2367)
    private String retrievedContextIds;

    @Column(name = "safety_flags", nullable = false, updatable = false, length = 256)
    private String safetyFlags;

    @Column(name = "provider_id", nullable = false, updatable = false, length = 64)
    private String providerId;

    @Column(name = "model_name", nullable = false, updatable = false, length = 128)
    private String modelName;

    @Column(name = "output_summary", nullable = false, updatable = false, length = 64)
    private String outputSummary;

    @Column(name = "output_fingerprint", updatable = false, length = 64)
    private String outputFingerprint;

    @Column(name = "output_characters", nullable = false, updatable = false)
    private int outputCharacters;

    @Column(name = "confidence_score", updatable = false, precision = 5, scale = 4)
    private BigDecimal confidenceScore;

    @Column(name = "tool_operation", nullable = false, updatable = false, length = 64)
    private String toolOperation;

    @Column(name = "tool_execution_state", nullable = false, updatable = false, length = 32)
    private String toolExecutionState;

    @Column(name = "latency_millis", nullable = false, updatable = false)
    private long latencyMillis;

    @Column(name = "correlation_id", nullable = false, updatable = false, length = 128)
    private String correlationId;

    @Column(name = "client_fingerprint", nullable = false, updatable = false, length = 64)
    private String clientFingerprint;

    /**
     * Canonical SHA-256 commitment over the redacted event fields. This is intentionally
     * independent of the database id and timestamp so the commitment can be reproduced by an
     * eventual outbox/anchoring workflow without exposing prompt or completion content.
     */
    @Column(name = "audit_hash_sha256", updatable = false, length = 64)
    private String auditHashSha256;

    @Column(name = "commitment_version", updatable = false)
    private Integer commitmentVersion;

    @Column(name = "occurred_at", nullable = false, updatable = false)
    private Instant occurredAt;

    protected AssistantRequestAuditEvent() {
        // required by JPA
    }

    AssistantRequestAuditEvent(
            AssistantAuditRecord record,
            String inputFingerprint,
            String outputFingerprint,
            String clientFingerprint) {
        id = UUID.randomUUID();
        conversationId = record.conversationId();
        ownerAccountId = record.ownerAccountId();
        requestKind = Objects.requireNonNull(record.requestKind(), "requestKind must not be null");
        outcome = Objects.requireNonNull(record.outcome(), "outcome must not be null");
        promptTemplateId = record.template().id();
        this.inputFingerprint = optionalDigest(inputFingerprint, "inputFingerprint");
        inputCharacters = nonNegative(record.inputCharacters(), "inputCharacters");
        estimatedInputTokens = nonNegative(record.estimatedInputTokens(), "estimatedInputTokens");
        requestedOutputTokens = nonNegative(record.requestedOutputTokens(), "requestedOutputTokens");
        retrievedContextIds = record.contextIds().isEmpty() ? record.contextState().name()
                : record.contextIds().stream()
                        .map(context -> context.chunkId() == null ? context.sourceId().toString()
                                : context.sourceId() + "/" + context.chunkId())
                        .distinct().sorted().collect(Collectors.joining(","));
        safetyFlags = safetyFlags(record);
        providerId = identifier(record.providerId(), 64);
        modelName = identifier(record.modelName(), 128);
        outputSummary = record.outputSummary().name();
        this.outputFingerprint = optionalDigest(outputFingerprint, "outputFingerprint");
        outputCharacters = nonNegative(record.outputCharacters(), "outputCharacters");
        confidenceScore = confidence(record.confidenceScore());
        toolOperation = record.toolOperation().name();
        toolExecutionState = record.toolExecutionState().name();
        latencyMillis = nonNegative(record.latencyMillis(), "latencyMillis");
        correlationId = record.correlationId().toString();
        this.clientFingerprint = digest(clientFingerprint, "clientFingerprint");
        commitmentVersion = CURRENT_COMMITMENT_VERSION;
        auditHashSha256 = commitment();
        occurredAt = Instant.now();
    }

    public UUID getId() {
        return id;
    }

    public UUID getConversationId() {
        return conversationId;
    }

    public UUID getOwnerAccountId() {
        return ownerAccountId;
    }

    public AssistantAuditRequestKind getRequestKind() {
        return requestKind;
    }

    public AssistantAuditOutcome getOutcome() {
        return outcome;
    }

    public String getSafetyFlags() {
        return safetyFlags;
    }

    public String getInputFingerprint() {
        return inputFingerprint;
    }

    public String getOutputFingerprint() {
        return outputFingerprint;
    }

    public String getOutputSummary() {
        return outputSummary;
    }

    public String getClientFingerprint() {
        return clientFingerprint;
    }

    public String getAuditHashSha256() {
        return auditHashSha256;
    }

    public String getCorrelationId() {
        return correlationId;
    }

    public Instant getOccurredAt() {
        return occurredAt;
    }

    private static String safetyFlags(AssistantAuditRecord record) {
        if (record.safetyFlags() == null) {
            return "NOT_ASSESSED";
        }
        return record.safetyFlags().isEmpty() ? "NONE"
                : record.safetyFlags().stream().map(Enum::name).sorted().collect(Collectors.joining(","));
    }

    private static String identifier(String value, int maximumLength) {
        if (value == null) {
            return "not-invoked";
        }
        if (value.length() > maximumLength || !IDENTIFIER.matcher(value).matches() || value.contains("://")) {
            return "unavailable";
        }
        String lower = value.toLowerCase(Locale.ROOT);
        if (lower.startsWith("sk-") || lower.startsWith("ghp_") || lower.startsWith("github_pat_")
                || (lower.startsWith("eyj") && lower.chars().filter(character -> character == '.').count() == 2L)) {
            return "unavailable";
        }
        return value;
    }

    /** The length-prefixed sequence is taken from the exact values written to PostgreSQL. */
    private String commitment() {
        StringBuilder canonical = new StringBuilder(768);
        Object[] fields = {
            commitmentVersion, conversationId, ownerAccountId, requestKind, outcome, promptTemplateId,
            inputFingerprint, inputCharacters, estimatedInputTokens, requestedOutputTokens, retrievedContextIds,
            safetyFlags, providerId, modelName, outputSummary, outputFingerprint, outputCharacters, confidenceScore,
            toolOperation, toolExecutionState, latencyMillis, correlationId, clientFingerprint
        };
        for (Object field : fields) {
            if (field == null) {
                canonical.append("-1:");
            } else {
                String text = field instanceof BigDecimal decimal ? decimal.toPlainString() : field.toString();
                canonical.append(text.length()).append(':').append(text);
            }
        }
        try {
            byte[] bytes = canonical.toString().getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("Audit commitment unavailable", exception);
        }
    }

    private static int nonNegative(int value, String name) {
        if (value < 0) {
            throw new IllegalArgumentException(name + " must not be negative");
        }
        return value;
    }

    private static long nonNegative(long value, String name) {
        if (value < 0) {
            throw new IllegalArgumentException(name + " must not be negative");
        }
        return value;
    }

    private static String optionalDigest(String value, String name) {
        if (value == null) {
            return null;
        }
        return digest(value, name);
    }

    private static String digest(String value, String name) {
        if (value == null || !value.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException(name + " must be a SHA-256 digest");
        }
        return value;
    }

    private static BigDecimal confidence(BigDecimal value) {
        if (value == null) {
            return null;
        }
        if (value.scale() > 4
                || value.compareTo(BigDecimal.ZERO) < 0
                || value.compareTo(BigDecimal.ONE) > 0) {
            throw new IllegalArgumentException("confidenceScore must be between zero and one");
        }
        return value.setScale(4);
    }
}
