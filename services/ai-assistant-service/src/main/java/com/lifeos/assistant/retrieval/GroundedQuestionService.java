package com.lifeos.assistant.retrieval;

import com.lifeos.assistant.audit.AssistantAuditDecision;
import com.lifeos.assistant.audit.AssistantAuditOutcome;
import com.lifeos.assistant.audit.AssistantAuditRecord.ContextId;
import com.lifeos.assistant.audit.AssistantAuditRecord.ContextState;
import com.lifeos.assistant.audit.AssistantAuditRecord.Output;
import com.lifeos.assistant.audit.AssistantAuditRecord.Template;
import com.lifeos.assistant.audit.AssistantAuditRecord;
import com.lifeos.assistant.audit.AssistantAuditRequestKind;
import com.lifeos.assistant.audit.AssistantAuditService;
import com.lifeos.assistant.authorization.AssistantSubject;
import com.lifeos.assistant.config.AiAssistantProperties;
import com.lifeos.assistant.conversation.AssistantConversationPurpose;
import com.lifeos.assistant.journal.AssistantJournalClient;
import com.lifeos.assistant.journal.AssistantJournalDeniedException;
import com.lifeos.assistant.journal.AssistantJournalUnavailableException;
import com.lifeos.assistant.provider.AssistantGenerationService;
import com.lifeos.assistant.provider.AssistantProviderRequest;
import com.lifeos.assistant.provider.AssistantProviderResponse;
import com.lifeos.assistant.safety.AssistantPromptDisposition;
import com.lifeos.assistant.safety.AssistantPromptSafetyAssessment;
import com.lifeos.assistant.safety.AssistantPromptSafetyService;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/** Retrieves only owner-filtered chunks and asks the configured provider to cite that evidence. */
@Service
public class GroundedQuestionService {

    private final QdrantVectorStore vectorStore;
    private final AssistantPromptSafetyService safetyService;
    private final AssistantGenerationService generationService;
    private final AssistantAuditService auditService;
    private final AiAssistantProperties properties;
    private final AssistantJournalClient profileClient;

    public GroundedQuestionService(
            QdrantVectorStore vectorStore,
            AssistantPromptSafetyService safetyService,
            AssistantGenerationService generationService,
            AssistantAuditService auditService,
            AiAssistantProperties properties,
            AssistantJournalClient profileClient) {
        this.vectorStore = vectorStore;
        this.safetyService = safetyService;
        this.generationService = generationService;
        this.auditService = auditService;
        this.properties = properties;
        this.profileClient = profileClient;
    }

    public GroundedAnswer answer(AssistantSubject subject, String query, Integer requestedOutputTokens, int limit) {
        Template template = Template.GROUNDED_ANSWER;
        var decision = groundedDecision(subject, template);
        int outputTokens = requestedOutputTokens == null ? properties.getMaxOutputTokens() : requestedOutputTokens;
        decision.requestedTokens(outputTokens);
        return decision.run(() -> {
            requireDocumentConsent(subject);
            AssistantPromptSafetyAssessment safety = assess(decision, query);
            decision.context(ContextState.UNAVAILABLE);
            QdrantVectorStore.SearchResult search = vectorStore.search(subject.accountId(), query, limit);
            if (!search.available()) {
                throw new GroundedAnswerUnavailableException();
            }
            var chunks = search.chunks().stream().limit(AssistantAuditRecord.MAX_CONTEXT_ENTRIES).toList();
            captureContext(decision, chunks);
            if (chunks.isEmpty()) {
                decision.insufficientEvidence();
                return new GroundedAnswer(
                        "I could not find enough indexed evidence in your documents to answer that safely.",
                        List.of(), false, true, "NONE", "NONE", null);
            }
            requireOutputBudget(decision, outputTokens);
            String context = evidence(chunks, "source");
            var request = new AssistantProviderRequest(
                    template.id(), AssistantConversationPurpose.GENERAL,
                    "Answer only from the evidence below. If it is insufficient, say so. Include source UUIDs.\n"
                            + "Question: " + safety.providerPrompt() + "\nEvidence:\n" + context,
                    outputTokens);
            AssistantProviderResponse response = decision.generate(generationService, request, Output.GROUNDED_ANSWER);
            List<UUID> sourceIds = chunks.stream().map(QdrantVectorStore.RetrievedChunk::documentId).distinct().toList();
            return new GroundedAnswer(
                    response.text(), sourceIds, true, false, response.providerId(), response.modelName(),
                    response.confidenceScore());
        });
    }

    public DocumentSummary summarize(AssistantSubject subject, UUID documentId, Integer requestedOutputTokens) {
        Template template = Template.DOCUMENT_SUMMARY;
        var decision = groundedDecision(subject, template);
        int outputTokens = requestedOutputTokens == null ? properties.getMaxOutputTokens() : requestedOutputTokens;
        decision.requestedTokens(outputTokens);
        return decision.run(() -> {
            requireDocumentConsent(subject);
            decision.context(ContextState.UNAVAILABLE);
            QdrantVectorStore.SearchResult search = vectorStore.fetchDocument(subject.accountId(), documentId);
            if (!search.available()) {
                throw new GroundedAnswerUnavailableException();
            }
            long version = search.chunks().stream()
                    .mapToLong(QdrantVectorStore.RetrievedChunk::documentVersion)
                    .max().orElse(-1L);
            List<QdrantVectorStore.RetrievedChunk> chunks = search.chunks().stream()
                    .filter(chunk -> documentId.equals(chunk.documentId()))
                    .filter(chunk -> chunk.documentVersion() == version)
                    .limit(8)
                    .toList();
            if (version < 0L || chunks.isEmpty()) {
                if (search.chunks().isEmpty()) {
                    decision.context(ContextState.EMPTY);
                    decision.failure(AssistantAuditOutcome.INSUFFICIENT_EVIDENCE);
                }
                throw new GroundedAnswerUnavailableException();
            }
            captureContext(decision, chunks);
            requireOutputBudget(decision, outputTokens);
            assess(decision, "Summarize document " + documentId);
            var request = new AssistantProviderRequest(
                    template.id(), AssistantConversationPurpose.GENERAL,
                    "Summarize only the document evidence below. Do not infer missing facts.\n" + evidence(chunks, "document"),
                    outputTokens);
            AssistantProviderResponse response = decision.generate(generationService, request, Output.DOCUMENT_SUMMARY);
            List<UUID> chunkIds = chunks.stream().map(QdrantVectorStore.RetrievedChunk::chunkId).toList();
            return new DocumentSummary(
                    documentId, version, chunkIds, response.text(), response.providerId(), response.modelName(),
                    response.confidenceScore());
        });
    }

    private AssistantAuditDecision groundedDecision(AssistantSubject subject, Template template) {
        var decision = new AssistantAuditDecision(
                auditService, AssistantAuditRequestKind.GENERATION_REQUEST, template, subject.accountId(), null);
        decision.context(ContextState.NOT_REACHED);
        return decision;
    }

    private AssistantPromptSafetyAssessment assess(AssistantAuditDecision decision, String prompt) {
        AssistantPromptSafetyAssessment assessment = safetyService.assess(prompt);
        decision.assessed(assessment);
        if (assessment.disposition() != AssistantPromptDisposition.SAFE) {
            decision.failure(assessment.disposition() == AssistantPromptDisposition.REJECT_INPUT_LIMIT
                    ? AssistantAuditOutcome.INPUT_LIMIT_REJECTED : AssistantAuditOutcome.PROMPT_REJECTED);
            throw new GroundedAnswerUnavailableException();
        }
        return assessment;
    }

    private void requireOutputBudget(AssistantAuditDecision decision, int outputTokens) {
        if (outputTokens < 1 || outputTokens > properties.getMaxOutputTokens()) {
            decision.failure(AssistantAuditOutcome.OUTPUT_LIMIT_REJECTED);
            throw new GroundedAnswerUnavailableException();
        }
    }

    private static void captureContext(AssistantAuditDecision decision, List<QdrantVectorStore.RetrievedChunk> chunks) {
        decision.context(chunks.stream().map(chunk -> new ContextId(chunk.documentId(), chunk.chunkId())).toList());
    }

    private static String evidence(List<QdrantVectorStore.RetrievedChunk> chunks, String idLabel) {
        return chunks.stream()
                .map(chunk -> "[" + idLabel + "=" + chunk.documentId() + ",chunk=" + chunk.chunkId() + "] " + chunk.snippet())
                .collect(Collectors.joining("\n"));
    }

    private void requireDocumentConsent(AssistantSubject subject) {
        try {
            AssistantJournalClient.PersonalizationSnapshot consent = profileClient.personalization(subject);
            if (consent == null || consent.allowedContextCategories() == null) {
                throw new GroundedAnswerUnavailableException();
            }
            if (!consent.consentGranted()
                    || !consent.personalizationEnabled()
                    || !consent.allowedContextCategories().contains("DOCUMENTS")) {
                throw new GroundedDocumentDeniedException();
            }
        } catch (AssistantJournalDeniedException exception) {
            throw new GroundedDocumentDeniedException();
        } catch (AssistantJournalUnavailableException exception) {
            throw new GroundedAnswerUnavailableException();
        }
    }

    public record GroundedAnswer(
            String content,
            List<UUID> sourceDocumentIds,
            boolean evidenceSufficient,
            boolean degraded,
            String providerId,
            String modelName,
            java.math.BigDecimal confidenceScore) {
    }

    public record DocumentSummary(
            UUID documentId,
            long documentVersion,
            List<UUID> sourceChunkIds,
            String content,
            String providerId,
            String modelName,
            java.math.BigDecimal confidenceScore) {
    }
}
