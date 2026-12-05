package com.lifeos.assistant.tool;

import com.lifeos.assistant.audit.AssistantAuditDecision;
import com.lifeos.assistant.audit.AssistantAuditRecord.Output;
import com.lifeos.assistant.audit.AssistantAuditRecord.Template;
import com.lifeos.assistant.audit.AssistantAuditRecord.ToolState;
import com.lifeos.assistant.audit.AssistantAuditRequestKind;
import com.lifeos.assistant.audit.AssistantAuditService;
import com.lifeos.assistant.authorization.AssistantSubject;
import com.lifeos.assistant.conversation.AssistantConversationService;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** Executes only explicitly confirmed, versioned assistant tools with downstream idempotency. */
@Service
public class AssistantToolExecutionService {

    private final AssistantTaskGoalClient taskGoalClient;
    private final AssistantAuditService auditService;
    private final AssistantToolConfirmationService confirmationService;
    private final AssistantConversationService conversationService;

    public AssistantToolExecutionService(
            AssistantTaskGoalClient taskGoalClient,
            AssistantAuditService auditService,
            AssistantToolConfirmationService confirmationService,
            AssistantConversationService conversationService) {
        this.taskGoalClient = taskGoalClient;
        this.auditService = auditService;
        this.confirmationService = confirmationService;
        this.conversationService = conversationService;
    }

    public AssistantTaskGoalClient.TaskCreationResult execute(
            AssistantSubject subject,
            UUID conversationId,
            AssistantToolOperation operation,
            String title,
            Integer priority,
            Instant dueAt,
            List<String> idempotencyKeys,
            boolean confirmed) {
        var decision = new AssistantAuditDecision(auditService, AssistantAuditRequestKind.TOOL_EXECUTION,
                Template.NOT_APPLICABLE, subject.accountId(), conversationId);
        decision.tool(operation);
        return decision.run(() -> {
            conversationService.requireOwnedConversation(subject, conversationId);
            String idempotencyKey = AssistantToolIdempotencyKey.requireSingle(idempotencyKeys, operation);
            if (operation != AssistantToolOperation.DRAFT_TASK
                    && operation != AssistantToolOperation.DRAFT_GOAL
                    && operation != AssistantToolOperation.DRAFT_FINANCIAL_NOTE) {
                throw new AssistantToolOperationNotAllowedException();
            }
            if (!confirmed) {
                throw new AssistantToolConfirmationRequiredException();
            }
            decision.confirmation(confirmationService.confirm(
                    conversationId, subject.accountId(), operation, title, priority, dueAt, idempotencyKey));
            if (operation == AssistantToolOperation.DRAFT_FINANCIAL_NOTE) {
                decision.toolOutcome(ToolState.PROPOSED, Output.TOOL_PROPOSAL, null);
                return new AssistantTaskGoalClient.TaskCreationResult(
                        null, title, "PROPOSED", 0, null, null, null, null,
                        priority == null ? 0 : priority, dueAt);
            }
            decision.toolAttempt();
            AssistantTaskGoalClient.TaskCreationResult result = operation == AssistantToolOperation.DRAFT_TASK
                    ? taskGoalClient.createTask(subject, title, priority, dueAt, idempotencyKey)
                    : taskGoalClient.createGoal(subject, title, priority, dueAt, idempotencyKey);
            if (result == null || result.id() == null || result.status() == null || result.version() < 0) {
                throw AssistantTaskToolException.indeterminate(null);
            }
            decision.toolOutcome(ToolState.COMPLETED, Output.TOOL_RESULT, result.id());
            return result;
        });
    }
}
