package com.lifeos.assistant.audit;

import com.lifeos.assistant.analytics.AssistantAnalyticsDeniedException;
import com.lifeos.assistant.analytics.AssistantAnalyticsUnavailableException;
import com.lifeos.assistant.audit.AssistantAuditRecord.ContextId;
import com.lifeos.assistant.audit.AssistantAuditRecord.ContextState;
import com.lifeos.assistant.audit.AssistantAuditRecord.Output;
import com.lifeos.assistant.audit.AssistantAuditRecord.Template;
import com.lifeos.assistant.audit.AssistantAuditRecord.ToolState;
import com.lifeos.assistant.conversation.AssistantConversationNotFoundException;
import com.lifeos.assistant.conversation.AssistantInputLimitExceededException;
import com.lifeos.assistant.conversation.AssistantOutputLimitExceededException;
import com.lifeos.assistant.conversation.AssistantPromptRejectedException;
import com.lifeos.assistant.finance.AssistantFinanceDeniedException;
import com.lifeos.assistant.finance.AssistantFinanceUnavailableException;
import com.lifeos.assistant.history.ConversationHistoryUnavailableException;
import com.lifeos.assistant.journal.AssistantJournalDeniedException;
import com.lifeos.assistant.journal.AssistantJournalUnavailableException;
import com.lifeos.assistant.observability.CorrelationIdSupport;
import com.lifeos.assistant.provider.AssistantGenerationService;
import com.lifeos.assistant.provider.AssistantProviderBusyException;
import com.lifeos.assistant.provider.AssistantProviderFailureException;
import com.lifeos.assistant.provider.AssistantProviderNotConfiguredException;
import com.lifeos.assistant.provider.AssistantProviderRequest;
import com.lifeos.assistant.provider.AssistantProviderResponse;
import com.lifeos.assistant.provider.AssistantProviderTimeoutException;
import com.lifeos.assistant.recommendation.AssistantRecommendationDeniedException;
import com.lifeos.assistant.recommendation.AssistantRecommendationUnavailableException;
import com.lifeos.assistant.retrieval.GroundedAnswerUnavailableException;
import com.lifeos.assistant.retrieval.GroundedDocumentDeniedException;
import com.lifeos.assistant.safety.AssistantPromptSafetyAssessment;
import com.lifeos.assistant.tool.AssistantTaskToolDeniedException;
import com.lifeos.assistant.tool.AssistantTaskToolUnavailableException;
import com.lifeos.assistant.tool.AssistantToolConfirmationConflictException;
import com.lifeos.assistant.tool.AssistantToolConfirmationRequiredException;
import com.lifeos.assistant.tool.AssistantToolConfirmationUnavailableException;
import com.lifeos.assistant.tool.AssistantToolOperation;
import com.lifeos.assistant.tool.AssistantToolOperationNotAllowedException;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** Thread-confined facts collected where a decision runs, with one terminal write before return. */
public final class AssistantAuditDecision {

    private final AssistantAuditService audit;
    private final AssistantAuditRequestKind kind;
    private final UUID owner;
    private final UUID correlationId = CorrelationIdSupport.currentOrGenerate();
    private UUID conversation;
    private final long started = System.nanoTime();
    private Template template;
    private AssistantPromptSafetyAssessment safety;
    private int requestedTokens;
    private ContextState contextState = ContextState.NOT_APPLICABLE;
    private List<ContextId> contextIds = List.of();
    private List<UUID> returnedContextIds = List.of();
    private String provider;
    private String model;
    private Output output = Output.NOT_GENERATED;
    private String completion;
    private int outputCharacters;
    private BigDecimal confidence;
    private AssistantToolOperation tool = AssistantToolOperation.NONE;
    private ToolState toolState = ToolState.NOT_REQUESTED;
    private UUID toolConfirmationId;
    private UUID toolResultId;
    private AssistantAuditOutcome outcome = AssistantAuditOutcome.ALLOWED;
    private AssistantAuditOutcome failure;

    public AssistantAuditDecision(
            AssistantAuditService audit, AssistantAuditRequestKind kind, Template template, UUID owner, UUID conversation) {
        this.audit = audit;
        this.kind = kind;
        this.template = template;
        this.owner = owner;
        this.conversation = conversation;
    }

    public <T> T run(Supplier<T> action) {
        T value;
        try {
            value = action.get();
        } catch (AssistantAuditUnavailableException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            recordFailure(exception);
            throw exception;
        }
        append(outcome);
        return value;
    }

    public void recordFailure(RuntimeException exception) {
        if (toolState == ToolState.ATTEMPTED) {
            toolState = switch (exception) {
                case AssistantTaskToolDeniedException ignored -> ToolState.DENIED;
                case AssistantTaskToolUnavailableException unavailable when !unavailable.mayHaveDispatched() ->
                        ToolState.NOT_DISPATCHED;
                default -> ToolState.INDETERMINATE;
            };
        }
        append(failure == null ? classify(exception) : failure);
    }

    public void conversation(UUID id) {
        conversation = id;
    }

    public void template(Template value) {
        template = value;
    }

    public void requestedTokens(int tokens) {
        requestedTokens = Math.max(0, tokens);
    }

    public void assessed(AssistantPromptSafetyAssessment assessment) {
        safety = assessment;
    }

    public void context(ContextState state) {
        contextState = state;
    }

    public void context(List<ContextId> ids) {
        contextIds = ids;
        contextState = ids.isEmpty() ? ContextState.EMPTY : ContextState.PRESENT;
    }

    public void returnedContext(List<UUID> ids) {
        returnedContextIds = ids;
    }

    public void localResult(String providerId, String modelName, Output classification, int characters) {
        provider = providerId;
        model = modelName;
        output = classification;
        outputCharacters = characters;
    }

    public AssistantProviderResponse generate(AssistantGenerationService generation, AssistantProviderRequest request, Output classification) {
        template = Template.fromId(request.promptTemplateId());
        requestedTokens(request.maxOutputTokens());
        provider = generation.providerId();
        model = generation.modelName();
        var response = generation.generate(request);
        provider = response.providerId();
        model = response.modelName();
        confidence = response.confidenceScore();
        completion = response.text();
        outputCharacters = completion.codePointCount(0, completion.length());
        output = classification;
        return response;
    }

    public void insufficientEvidence() {
        outcome = AssistantAuditOutcome.INSUFFICIENT_EVIDENCE;
        output = Output.INSUFFICIENT_EVIDENCE;
    }

    public void failure(AssistantAuditOutcome classification) {
        failure = classification;
    }

    public void tool(AssistantToolOperation operation) {
        tool = operation == null ? AssistantToolOperation.NONE : operation;
        toolState = tool == AssistantToolOperation.NONE ? ToolState.NOT_REQUESTED : ToolState.NOT_EXECUTED;
    }

    public void confirmation(UUID id) {
        toolConfirmationId = id;
    }

    public void toolAttempt() {
        toolState = ToolState.ATTEMPTED;
        append(AssistantAuditOutcome.TOOL_ATTEMPTED);
    }

    public void toolOutcome(ToolState state, Output classification, UUID resultId) {
        toolState = state;
        toolResultId = resultId;
        outcome = AssistantAuditOutcome.TOOL_EXECUTED;
        output = classification;
    }

    public void append(AssistantAuditOutcome classification) {
        audit.record(new AssistantAuditRecord(
                conversation, owner, kind, classification, template,
                safety == null ? null : safety.providerPrompt(),
                safety == null ? 0 : safety.inputCharacters(),
                safety == null ? 0 : safety.estimatedInputTokens(),
                requestedTokens, contextState, contextIds, returnedContextIds,
                safety == null ? null : safety.flags(),
                provider, model, output, completion, outputCharacters, confidence, tool, toolState, toolConfirmationId, toolResultId,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), correlationId));
    }

    private static AssistantAuditOutcome classify(RuntimeException exception) {
        return switch (exception) {
            case AssistantConversationNotFoundException ignored -> AssistantAuditOutcome.NOT_FOUND;
            case AssistantPromptRejectedException ignored -> AssistantAuditOutcome.PROMPT_REJECTED;
            case AssistantInputLimitExceededException ignored -> AssistantAuditOutcome.INPUT_LIMIT_REJECTED;
            case AssistantOutputLimitExceededException ignored -> AssistantAuditOutcome.OUTPUT_LIMIT_REJECTED;
            case AssistantProviderNotConfiguredException ignored -> AssistantAuditOutcome.PROVIDER_NOT_CONFIGURED;
            case AssistantProviderTimeoutException ignored -> AssistantAuditOutcome.PROVIDER_TIMEOUT;
            case AssistantProviderBusyException ignored -> AssistantAuditOutcome.PROVIDER_BUSY;
            case AssistantProviderFailureException ignored -> AssistantAuditOutcome.PROVIDER_FAILED;
            case ConversationHistoryUnavailableException ignored -> AssistantAuditOutcome.HISTORY_UNAVAILABLE;
            case AssistantToolOperationNotAllowedException ignored -> AssistantAuditOutcome.TOOL_REJECTED;
            case AssistantToolConfirmationRequiredException ignored -> AssistantAuditOutcome.CONFIRMATION_REQUIRED;
            case AssistantToolConfirmationConflictException ignored -> AssistantAuditOutcome.CONFIRMATION_CONFLICT;
            case AssistantToolConfirmationUnavailableException ignored -> AssistantAuditOutcome.CONFIRMATION_UNAVAILABLE;
            case AssistantTaskToolDeniedException ignored -> AssistantAuditOutcome.TOOL_REJECTED;
            case AssistantTaskToolUnavailableException ignored -> AssistantAuditOutcome.TOOL_FAILED;
            default -> classifyDependency(exception);
        };
    }

    private static AssistantAuditOutcome classifyDependency(RuntimeException exception) {
        if (exception instanceof GroundedDocumentDeniedException
                || exception instanceof AssistantRecommendationDeniedException
                || exception instanceof AssistantFinanceDeniedException
                || exception instanceof AssistantJournalDeniedException
                || exception instanceof AssistantAnalyticsDeniedException) {
            return AssistantAuditOutcome.ACCESS_DENIED;
        }
        if (exception instanceof GroundedAnswerUnavailableException
                || exception instanceof AssistantRecommendationUnavailableException
                || exception instanceof AssistantFinanceUnavailableException
                || exception instanceof AssistantJournalUnavailableException
                || exception instanceof AssistantAnalyticsUnavailableException) {
            return AssistantAuditOutcome.DEPENDENCY_UNAVAILABLE;
        }
        return exception instanceof IllegalArgumentException
                ? AssistantAuditOutcome.INVALID_REQUEST : AssistantAuditOutcome.INTERNAL_FAILURE;
    }
}
