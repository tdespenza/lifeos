package com.lifeos.assistant.audit;

import com.lifeos.assistant.safety.AssistantSafetyFlag;
import com.lifeos.assistant.tool.AssistantToolOperation;
import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Decision facts. Prompt and completion values are accepted only for keyed fingerprinting. */
public record AssistantAuditRecord(
        UUID conversationId,
        UUID ownerAccountId,
        AssistantAuditRequestKind requestKind,
        AssistantAuditOutcome outcome,
        Template template,
        String inputForFingerprintOnly,
        int inputCharacters,
        int estimatedInputTokens,
        int requestedOutputTokens,
        ContextState contextState,
        List<ContextId> contextIds,
        List<UUID> returnedContextIds,
        Set<AssistantSafetyFlag> safetyFlags,
        String providerId,
        String modelName,
        Output outputSummary,
        String outputForFingerprintOnly,
        int outputCharacters,
        BigDecimal confidenceScore,
        AssistantToolOperation toolOperation,
        ToolState toolExecutionState,
        UUID toolConfirmationId,
        UUID toolResultId,
        long latencyMillis,
        UUID correlationId) {

    public static final int MAX_CONTEXT_ENTRIES = 32;
    private static final int MAX_RETURNED_CONTEXT_ENTRIES = 8;

    public AssistantAuditRecord {
        Objects.requireNonNull(correlationId);
        if (contextIds.size() > MAX_CONTEXT_ENTRIES || returnedContextIds.size() > MAX_RETURNED_CONTEXT_ENTRIES) {
            throw new IllegalArgumentException("Audit context exceeds its entry bound");
        }
        contextIds = List.copyOf(contextIds);
        returnedContextIds = List.copyOf(returnedContextIds);
        safetyFlags = safetyFlags == null ? null : Set.copyOf(safetyFlags);
    }

    @Override
    public String toString() {
        return "AssistantAuditRecord[redacted]";
    }

    public enum Template {
        NOT_APPLICABLE("NOT_APPLICABLE"),
        GENERAL("assistant-general-v1"),
        GOAL_PLANNING("assistant-goal-planning-v1"),
        FINANCIAL_INSIGHT("assistant-financial-insight-v1"),
        SESSION_SUMMARY("assistant-session-summary-v1"),
        GROUNDED_ANSWER("assistant-grounded-document-answer-v1"),
        DOCUMENT_SUMMARY("assistant-document-summary-v1"),
        RECOMMENDATIONS("assistant-goal-planning-recommendations-v1"),
        FINANCE("assistant-finance-insights-v1"),
        JOURNAL("assistant-journal-summary-v1"),
        ANALYTICS("assistant-analytics-recommendations-v1");

        private final String id;

        Template(String id) {
            this.id = id;
        }

        public String id() {
            return id;
        }

        static Template fromId(String id) {
            for (Template template : values()) {
                if (template.id.equals(id)) {
                    return template;
                }
            }
            throw new IllegalArgumentException("Unregistered audit template");
        }
    }

    public enum Output {
        NOT_GENERATED, CONVERSATION_RESPONSE, SESSION_SUMMARY, GROUNDED_ANSWER, DOCUMENT_SUMMARY,
        INSUFFICIENT_EVIDENCE, NO_ACTIONABLE_ITEMS, GOAL_RECOMMENDATIONS, FINANCE_INSIGHTS,
        JOURNAL_SUMMARY, ANALYTICS_RECOMMENDATIONS, TOOL_PROPOSAL, TOOL_RESULT
    }

    public enum ContextState {
        NOT_APPLICABLE, NOT_REACHED, UNAVAILABLE, EMPTY, AGGREGATE, PRESENT
    }

    public record ContextId(UUID sourceId, UUID chunkId) {
        public ContextId {
            Objects.requireNonNull(sourceId);
        }
    }

    public enum ToolState {
        NOT_REQUESTED, NOT_EXECUTED, NOT_DISPATCHED, ATTEMPTED, PROPOSED, COMPLETED, REJECTED, DENIED,
        IDEMPOTENCY_CONFLICT, INDETERMINATE
    }
}
