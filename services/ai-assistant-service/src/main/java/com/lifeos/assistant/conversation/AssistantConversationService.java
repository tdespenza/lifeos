package com.lifeos.assistant.conversation;

import com.lifeos.assistant.audit.AssistantAuditDecision;
import com.lifeos.assistant.audit.AssistantAuditRecord.ContextId;
import com.lifeos.assistant.audit.AssistantAuditRecord.ContextState;
import com.lifeos.assistant.audit.AssistantAuditRecord.Output;
import com.lifeos.assistant.audit.AssistantAuditRecord.Template;
import com.lifeos.assistant.audit.AssistantAuditRequestKind;
import com.lifeos.assistant.audit.AssistantAuditService;
import com.lifeos.assistant.authorization.AssistantSubject;
import com.lifeos.assistant.config.AiAssistantProperties;
import com.lifeos.assistant.history.AssistantConversationHistoryStore;
import com.lifeos.assistant.history.ConversationHistoryUnavailableException;
import com.lifeos.assistant.provider.AssistantGenerationService;
import com.lifeos.assistant.provider.AssistantProviderBusyException;
import com.lifeos.assistant.provider.AssistantProviderFailureException;
import com.lifeos.assistant.provider.AssistantProviderNotConfiguredException;
import com.lifeos.assistant.provider.AssistantProviderRequest;
import com.lifeos.assistant.provider.AssistantProviderResponse;
import com.lifeos.assistant.provider.AssistantProviderTimeoutException;
import com.lifeos.assistant.safety.AssistantPromptDisposition;
import com.lifeos.assistant.safety.AssistantPromptSafetyAssessment;
import com.lifeos.assistant.safety.AssistantPromptSafetyService;
import com.lifeos.assistant.tool.AssistantToolOperation;
import com.lifeos.assistant.tool.AssistantToolOperationNotAllowedException;
import com.lifeos.assistant.tool.AssistantToolPlan;
import com.lifeos.assistant.tool.AssistantToolPolicy;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Owner-scoped assistant interaction lifecycle. Conversation content remains ephemeral by default;
 * an explicitly configured history store may retain bounded, encrypted, PII-redacted messages.
 */
@Service
public class AssistantConversationService {

    private final AssistantConversationRepository conversationRepository;
    private final AssistantPromptSafetyService promptSafetyService;
    private final AssistantToolPolicy toolPolicy;
    private final AssistantGenerationService generationService;
    private final AssistantAuditService auditService;
    private final AssistantRequestMetrics metrics;
    private final AiAssistantProperties properties;
    private final AssistantConversationHistoryStore historyStore;

    public AssistantConversationService(
            AssistantConversationRepository conversationRepository,
            AssistantPromptSafetyService promptSafetyService,
            AssistantToolPolicy toolPolicy,
            AssistantGenerationService generationService,
            AssistantAuditService auditService,
            AssistantRequestMetrics metrics,
            AiAssistantProperties properties,
            AssistantConversationHistoryStore historyStore) {
        this.conversationRepository = conversationRepository;
        this.promptSafetyService = promptSafetyService;
        this.toolPolicy = toolPolicy;
        this.generationService = generationService;
        this.auditService = auditService;
        this.metrics = metrics;
        this.properties = properties;
        this.historyStore = historyStore;
    }

    public AssistantConversation createConversation(AssistantSubject subject, AssistantConversationPurpose purpose) {
        var decision = new AssistantAuditDecision(
                auditService, AssistantAuditRequestKind.CONVERSATION_CREATE, Template.NOT_APPLICABLE,
                subject.accountId(), null);
        return decision.run(() -> {
            AssistantConversation conversation = conversationRepository.saveAndFlush(
                    AssistantConversation.create(subject.accountId(), purpose));
            decision.conversation(conversation.getId());
            metrics.record(purpose, "conversation_created");
            return conversation;
        });
    }

    public AssistantConversation readConversation(AssistantSubject subject, UUID conversationId) {
        return conversationReadDecision(subject, conversationId).run(() -> {
            AssistantConversation conversation = requireOwnedConversation(subject, conversationId);
            metrics.record(conversation.getPurpose(), "conversation_read");
            return conversation;
        });
    }

    public AssistantGenerationResult requestResponse(
            AssistantSubject subject,
            UUID conversationId,
            String message,
            Integer requestedOutputTokens,
            String requestedToolOperation) {
        var decision = generationDecision(subject, conversationId, Template.NOT_APPLICABLE);
        int outputTokens = requestedOutputTokens == null ? properties.getMaxOutputTokens() : requestedOutputTokens;
        decision.requestedTokens(outputTokens);
        GeneratedTurn turn = decision.run(() -> {
            AssistantConversation conversation = requireOwnedConversation(subject, conversationId);
            AssistantConversationPurpose purpose = conversation.getPurpose();
            Template template = template(purpose);
            decision.template(template);
            AssistantPromptSafetyAssessment safety = promptSafetyService.assess(message);
            decision.assessed(safety);
            if (outputTokens < 1 || outputTokens > properties.getMaxOutputTokens()) {
                metrics.record(purpose, "output_limit_rejected");
                throw new AssistantOutputLimitExceededException();
            }
            AssistantToolOperation toolOperation = resolveToolOperation(purpose, requestedToolOperation);
            decision.tool(toolOperation);
            if (safety.disposition() == AssistantPromptDisposition.REJECT_PROMPT_INJECTION) {
                metrics.record(purpose, "prompt_rejected");
                throw new AssistantPromptRejectedException();
            }
            if (safety.disposition() == AssistantPromptDisposition.REJECT_INPUT_LIMIT) {
                metrics.record(purpose, "input_limit_rejected");
                throw new AssistantInputLimitExceededException();
            }
            var request = new AssistantProviderRequest(
                    template.id(), purpose, safety.providerPrompt(), outputTokens);
            AssistantProviderResponse response = generate(decision, request, Output.CONVERSATION_RESPONSE);
            AssistantToolPlan toolPlan = toolPolicy.notExecuted(toolOperation, "CROSS_SERVICE_MUTATION_TOOLS_NOT_ENABLED");
            return new GeneratedTurn(safety.providerPrompt(), new AssistantGenerationResult(
                    conversationId, purpose, response.text(), safety.estimatedInputTokens(), outputTokens,
                    safety.flags().stream().map(Enum::name).sorted().toList(), toolPlan,
                    response.providerId(), response.modelName(), response.confidenceScore()));
        });

        // The PostgreSQL generation audit commits before either MongoDB history append.
        try {
            historyStore.append(subject.accountId(), conversationId, "user", turn.redactedPrompt());
            historyStore.append(subject.accountId(), conversationId, "assistant", turn.result().content());
        } catch (RuntimeException exception) {
            new AssistantAuditDecision(auditService, AssistantAuditRequestKind.CONVERSATION_RETENTION,
                    Template.NOT_APPLICABLE, subject.accountId(), conversationId).recordFailure(exception);
            throw exception;
        }
        metrics.record(turn.result().purpose(), "provider_response");
        return turn.result();
    }

    private record GeneratedTurn(String redactedPrompt, AssistantGenerationResult result) {
    }

    public List<AssistantConversationHistoryStore.HistoryEntry> readHistory(
            AssistantSubject subject, UUID conversationId) {
        return conversationReadDecision(subject, conversationId).run(() -> {
            AssistantConversation conversation = requireOwnedConversation(subject, conversationId);
            var history = historyStore.read(conversation.getOwnerAccountId(), conversation.getId());
            metrics.record(conversation.getPurpose(), "conversation_read");
            return history;
        });
    }

    public AssistantConversationSummaryResult summarizeConversation(
            AssistantSubject subject, UUID conversationId, Integer requestedOutputTokens) {
        var decision = generationDecision(subject, conversationId, Template.SESSION_SUMMARY);
        decision.context(ContextState.NOT_REACHED);
        int outputTokens = requestedOutputTokens == null ? properties.getMaxOutputTokens() : requestedOutputTokens;
        decision.requestedTokens(outputTokens);
        return decision.run(() -> {
            AssistantConversation conversation = requireOwnedConversation(subject, conversationId);
            decision.context(ContextState.UNAVAILABLE);
            List<AssistantConversationHistoryStore.HistoryEntry> history = historyStore.read(
                    conversation.getOwnerAccountId(), conversation.getId());
            if (history.isEmpty()) {
                decision.context(ContextState.EMPTY);
                throw new ConversationHistoryUnavailableException(
                        new IllegalStateException("conversation has no retained messages"));
            }
            decision.context(ContextState.NOT_REACHED);
            if (outputTokens < 1 || outputTokens > properties.getMaxOutputTokens()) {
                throw new AssistantOutputLimitExceededException();
            }
            Transcript transcript = boundedTranscript(history);
            decision.context(transcript.sourceIds());
            AssistantPromptSafetyAssessment safety = promptSafetyService.assess(
                    "Summarize the following retained conversation in a concise, factual form.\n" + transcript.content());
            decision.assessed(safety);
            if (safety.disposition() == AssistantPromptDisposition.REJECT_PROMPT_INJECTION) {
                throw new AssistantPromptRejectedException();
            }
            if (safety.disposition() == AssistantPromptDisposition.REJECT_INPUT_LIMIT) {
                throw new AssistantInputLimitExceededException();
            }
            var request = new AssistantProviderRequest(
                    Template.SESSION_SUMMARY.id(), AssistantConversationPurpose.SESSION_SUMMARY,
                    safety.providerPrompt(), outputTokens);
            AssistantProviderResponse response = generate(decision, request, Output.SESSION_SUMMARY);
            metrics.record(AssistantConversationPurpose.SESSION_SUMMARY, "summary_response");
            return new AssistantConversationSummaryResult(
                    conversation.getId(), history.size(), response.text(), response.providerId(),
                    response.modelName(), response.confidenceScore());
        });
    }

    private AssistantProviderResponse generate(
            AssistantAuditDecision decision, AssistantProviderRequest request, Output classification) {
        try {
            return decision.generate(generationService, request, classification);
        } catch (AssistantProviderNotConfiguredException exception) {
            metrics.record(request.purpose(), "provider_not_configured");
            throw exception;
        } catch (AssistantProviderTimeoutException | AssistantProviderBusyException exception) {
            metrics.record(request.purpose(), "provider_unavailable");
            throw exception;
        } catch (AssistantProviderFailureException exception) {
            metrics.record(request.purpose(), "provider_failed");
            throw exception;
        }
    }

    private static Transcript boundedTranscript(List<AssistantConversationHistoryStore.HistoryEntry> history) {
        int maxCharacters = 8_192;
        StringBuilder transcript = new StringBuilder();
        List<ContextId> sourceIds = new ArrayList<>();
        int start = Math.max(0, history.size() - 16);
        for (int index = start; index < history.size(); index++) {
            AssistantConversationHistoryStore.HistoryEntry entry = history.get(index);
            int remaining = maxCharacters - transcript.length() - entry.role().length() - 3;
            if (remaining <= 0) {
                break;
            }
            transcript.append(entry.role()).append(": ")
                    .append(entry.content(), 0, Math.min(remaining, entry.content().length())).append('\n');
            sourceIds.add(new ContextId(entry.id(), null));
        }
        return new Transcript(transcript.toString(), sourceIds);
    }

    private record Transcript(String content, List<ContextId> sourceIds) {
    }

    /** Owner lookup for callers that audit the encompassing operation. */
    public AssistantConversation requireOwnedConversation(AssistantSubject subject, UUID conversationId) {
        return conversationRepository.findByIdAndOwnerAccountId(conversationId, subject.accountId())
                .orElseThrow(() -> {
                    metrics.record(AssistantConversationPurpose.GENERAL, "conversation_not_found");
                    return new AssistantConversationNotFoundException();
                });
    }

    private AssistantToolOperation resolveToolOperation(AssistantConversationPurpose purpose, String operation) {
        try {
            return toolPolicy.resolve(operation);
        } catch (AssistantToolOperationNotAllowedException exception) {
            metrics.record(purpose, "tool_rejected");
            throw exception;
        }
    }

    private AssistantAuditDecision conversationReadDecision(AssistantSubject subject, UUID conversationId) {
        return new AssistantAuditDecision(auditService, AssistantAuditRequestKind.CONVERSATION_READ,
                Template.NOT_APPLICABLE, subject.accountId(), conversationId);
    }

    private AssistantAuditDecision generationDecision(
            AssistantSubject subject, UUID conversationId, Template template) {
        return new AssistantAuditDecision(auditService, AssistantAuditRequestKind.GENERATION_REQUEST,
                template, subject.accountId(), conversationId);
    }

    private static Template template(AssistantConversationPurpose purpose) {
        return switch (purpose) {
            case GENERAL -> Template.GENERAL;
            case GOAL_PLANNING -> Template.GOAL_PLANNING;
            case FINANCIAL_INSIGHT -> Template.FINANCIAL_INSIGHT;
            case SESSION_SUMMARY -> Template.SESSION_SUMMARY;
        };
    }
}
