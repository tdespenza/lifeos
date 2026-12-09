package com.lifeos.assistant.retrieval;

import com.lifeos.assistant.audit.AssistantAuditOutcome;
import com.lifeos.assistant.audit.AssistantAuditRecord;
import com.lifeos.assistant.audit.AssistantAuditRequestKind;
import com.lifeos.assistant.audit.AssistantAuditService;
import com.lifeos.assistant.audit.AssistantAuditUnavailableException;
import com.lifeos.assistant.authorization.AssistantSubject;
import com.lifeos.assistant.conversation.AssistantRequestMetrics;
import com.lifeos.assistant.config.AiAssistantProperties;
import com.lifeos.assistant.journal.AssistantJournalClient;
import com.lifeos.assistant.journal.AssistantJournalDeniedException;
import com.lifeos.assistant.journal.AssistantJournalUnavailableException;
import com.lifeos.assistant.observability.RequestContext;
import com.lifeos.assistant.provider.AssistantGenerationService;
import com.lifeos.assistant.provider.AssistantProviderRequest;
import com.lifeos.assistant.provider.AssistantProviderResponse;
import com.lifeos.assistant.provider.AssistantProviderBusyException;
import com.lifeos.assistant.provider.AssistantProviderFailureException;
import com.lifeos.assistant.provider.AssistantProviderNotConfiguredException;
import com.lifeos.assistant.provider.AssistantProviderTimeoutException;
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
    private final AssistantVaultClient vaultClient;
    private final AssistantRequestMetrics metrics;

    public GroundedQuestionService(
            QdrantVectorStore vectorStore,
            AssistantPromptSafetyService safetyService,
            AssistantGenerationService generationService,
            AssistantAuditService auditService,
            AiAssistantProperties properties,
            AssistantJournalClient profileClient, AssistantVaultClient vaultClient, AssistantRequestMetrics metrics) {
        this.vectorStore = vectorStore;
        this.safetyService = safetyService;
        this.generationService = generationService;
        this.auditService = auditService;
        this.properties = properties;
        this.profileClient = profileClient;
        this.vaultClient = vaultClient;
        this.metrics = metrics;
    }

    public GroundedAnswer answer(AssistantSubject subject, String query, Integer requestedOutputTokens, int limit) {
        long started = System.nanoTime();
        int outputTokens = requestedOutputTokens == null ? properties.getMaxOutputTokens() : requestedOutputTokens;
        requireDocumentConsent(subject);
        AssistantPromptSafetyAssessment safety = safetyService.assess(query);
        if (safety.disposition() != AssistantPromptDisposition.SAFE) {
            throw new GroundedAnswerUnavailableException();
        }
        QdrantVectorStore.SearchResult search = vectorStore.search(subject.accountId(), query, limit);
        if (!search.available()) {
            audit(subject, query, safety, List.of(), AssistantAuditOutcome.PROVIDER_FAILED, "NOT_GENERATED", 0, started, outputTokens, null);
            throw new GroundedAnswerUnavailableException();
        }
        if (search.chunks().isEmpty()) {
            audit(subject, query, safety, List.of(), AssistantAuditOutcome.ALLOWED, "INSUFFICIENT_EVIDENCE", 0, started, outputTokens, null);
            return new GroundedAnswer(
                    "I could not find enough indexed evidence in your documents to answer that safely.",
                    List.of(), false, true, "NONE", "NONE", null);
        }
        if (outputTokens < 1 || outputTokens > properties.getMaxOutputTokens()) {
            throw new GroundedAnswerUnavailableException();
        }
        String context = search.chunks().stream()
                .map(chunk -> "[source=" + chunk.documentId() + ",chunk=" + chunk.chunkId() + "] " + chunk.snippet())
                .collect(Collectors.joining("\n"));
        AssistantProviderResponse response;
        try {
            response = generationService.generate(new AssistantProviderRequest(
                    "assistant-grounded-document-answer-v1",
                    com.lifeos.assistant.conversation.AssistantConversationPurpose.GENERAL,
                    "Answer only from the evidence below. If it is insufficient, say so. Include source UUIDs.\n"
                            + "Question: " + safety.providerPrompt() + "\nEvidence:\n" + context,
                    outputTokens));
        } catch (AssistantProviderNotConfiguredException exception) {
            audit(subject, query, safety, sourceIds(search), AssistantAuditOutcome.PROVIDER_NOT_CONFIGURED,
                    "NOT_GENERATED", 0, started, outputTokens, null);
            throw exception;
        } catch (AssistantProviderTimeoutException exception) {
            audit(subject, query, safety, sourceIds(search), AssistantAuditOutcome.PROVIDER_TIMEOUT,
                    "NOT_GENERATED", 0, started, outputTokens, null);
            throw exception;
        } catch (AssistantProviderBusyException exception) {
            audit(subject, query, safety, sourceIds(search), AssistantAuditOutcome.TOOL_FAILED,
                    "NOT_GENERATED", 0, started, outputTokens, null);
            throw exception;
        } catch (AssistantProviderFailureException exception) {
            audit(subject, query, safety, sourceIds(search), AssistantAuditOutcome.PROVIDER_FAILED,
                    "NOT_GENERATED", 0, started, outputTokens, null);
            throw exception;
        }
        List<UUID> sourceIds = search.chunks().stream().map(QdrantVectorStore.RetrievedChunk::documentId).distinct().toList();
        audit(subject, query, safety, sourceIds, AssistantAuditOutcome.ALLOWED, "GROUNDED_ANSWER", response.text().length(), started, outputTokens, response);
        return new GroundedAnswer(
                response.text(), sourceIds, true, false, response.providerId(), response.modelName(), response.confidenceScore());
    }

    public DocumentSummary summarize(AssistantSubject subject, UUID documentId, Integer requestedOutputTokens) {
        long started = System.nanoTime();
        int outputTokens = requestedOutputTokens == null ? properties.getMaxOutputTokens() : requestedOutputTokens;
        if (outputTokens < 1 || outputTokens > properties.getMaxOutputTokens()) {
            summaryAudit(subject, documentId, List.of(), 0, null, AssistantAuditOutcome.OUTPUT_LIMIT_REJECTED,
                    "OUTPUT_LIMIT_REJECTED", null, started);
            throw new GroundedAnswerUnavailableException();
        }
        try {
            requireDocumentConsent(subject);
        } catch (GroundedDocumentDeniedException exception) {
            summaryAudit(subject, documentId, List.of(), outputTokens, null, AssistantAuditOutcome.TOOL_REJECTED,
                    "CONSENT_DENIED", null, started);
            throw exception;
        } catch (GroundedAnswerUnavailableException exception) {
            summaryAudit(subject, documentId, List.of(), outputTokens, null, AssistantAuditOutcome.TOOL_FAILED,
                    "CONSENT_UNAVAILABLE", null, started);
            throw exception;
        }
        String instruction = "Summarize only the document evidence below. Do not infer missing facts.\n";
        int promptLimit = Math.min(properties.getMaxMessageCharacters(), properties.getMaxEstimatedInputTokens() * 2);
        int minimumSourceOverhead = "Document: ".length() + 36 + "\nChunks in order: ".length()
                + 36 + "\nEvidence:\n".length();
        int evidenceBudget = Math.min(8192, promptLimit - instruction.length() - minimumSourceOverhead);
        if (evidenceBudget < 1) {
            summaryAudit(subject, documentId, List.of(), outputTokens, null, AssistantAuditOutcome.TOOL_FAILED,
                    "PROMPT_LIMIT", null, started);
            throw new GroundedAnswerUnavailableException();
        }
        AssistantVaultClient.Evidence evidence;
        try {
            evidence = vaultClient.evidence(subject, documentId, evidenceBudget);
        } catch (GroundedAnswerUnavailableException exception) {
            summaryAudit(subject, documentId, List.of(), outputTokens, null, AssistantAuditOutcome.TOOL_FAILED,
                    "EVIDENCE_UNAVAILABLE", null, started);
            throw exception;
        }
        AssistantPromptSafetyAssessment evidenceSafety = safetyService.assess(evidence.chunks().stream()
                .map(AssistantVaultClient.Chunk::text).collect(Collectors.joining()));
        if (evidenceSafety.disposition() != AssistantPromptDisposition.SAFE) {
            summaryAudit(subject, documentId, evidence.chunks(), outputTokens, evidenceSafety, AssistantAuditOutcome.PROMPT_REJECTED,
                    "PROMPT_REJECTED", null, started);
            throw new GroundedAnswerUnavailableException();
        }
        String sources = evidence.chunks().stream().map(chunk -> chunk.chunkId().toString())
                .collect(Collectors.joining(","));
        String prompt = instruction + "Document: " + documentId + "\nChunks in order: " + sources
                + "\nEvidence:\n" + evidenceSafety.providerPrompt();
        java.util.Set<UUID> trustedSourceIds = evidence.chunks().stream().map(AssistantVaultClient.Chunk::chunkId)
                .collect(Collectors.toSet());
        trustedSourceIds.add(documentId);
        AssistantPromptSafetyAssessment promptSafety = safetyService.assess(prompt, trustedSourceIds);
        java.util.Set<com.lifeos.assistant.safety.AssistantSafetyFlag> combinedFlags = new java.util.HashSet<>(promptSafety.flags());
        combinedFlags.addAll(evidenceSafety.flags());
        AssistantPromptSafetyAssessment safety = new AssistantPromptSafetyAssessment(promptSafety.providerPrompt(),
                promptSafety.inputCharacters(), promptSafety.estimatedInputTokens(), combinedFlags, promptSafety.disposition());
        if (safety.disposition() != AssistantPromptDisposition.SAFE
                || safety.providerPrompt().codePointCount(0, safety.providerPrompt().length()) > promptLimit
                || !safety.providerPrompt().contains(documentId.toString())
                || evidence.chunks().stream().anyMatch(chunk -> !safety.providerPrompt().contains(chunk.chunkId().toString()))) {
            summaryAudit(subject, documentId, evidence.chunks(), outputTokens, safety, AssistantAuditOutcome.PROMPT_REJECTED,
                    "PROMPT_REJECTED", null, started);
            throw new GroundedAnswerUnavailableException();
        }
        AssistantProviderResponse response;
        try {
            response = generationService.generate(new AssistantProviderRequest(
                    "assistant-document-summary-v1",
                    com.lifeos.assistant.conversation.AssistantConversationPurpose.GENERAL,
                    safety.providerPrompt(), outputTokens));
        } catch (AssistantProviderNotConfiguredException exception) {
            summaryAudit(subject, documentId, evidence.chunks(), outputTokens, safety, AssistantAuditOutcome.PROVIDER_NOT_CONFIGURED,
                    "PROVIDER_NOT_CONFIGURED", null, started);
            throw exception;
        } catch (AssistantProviderTimeoutException exception) {
            summaryAudit(subject, documentId, evidence.chunks(), outputTokens, safety, AssistantAuditOutcome.PROVIDER_TIMEOUT,
                    "PROVIDER_TIMEOUT", null, started);
            throw exception;
        } catch (AssistantProviderBusyException exception) {
            summaryAudit(subject, documentId, evidence.chunks(), outputTokens, safety, AssistantAuditOutcome.TOOL_FAILED,
                    "PROVIDER_BUSY", null, started);
            throw exception;
        } catch (AssistantProviderFailureException exception) {
            summaryAudit(subject, documentId, evidence.chunks(), outputTokens, safety, AssistantAuditOutcome.PROVIDER_FAILED,
                    "PROVIDER_FAILED", null, started);
            throw exception;
        }
        List<UUID> chunkIds = evidence.chunks().stream().map(AssistantVaultClient.Chunk::chunkId).toList();
        summaryAudit(subject, documentId, evidence.chunks(), outputTokens, safety, AssistantAuditOutcome.ALLOWED,
                "DOCUMENT_SUMMARY", response, started);
        return new DocumentSummary(documentId, evidence.documentVersion(), chunkIds, response.text(),
                response.providerId(), response.modelName(), response.confidenceScore());
    }

    private void summaryAudit(AssistantSubject subject, UUID documentId, List<AssistantVaultClient.Chunk> chunks,
            int outputTokens, AssistantPromptSafetyAssessment safety, AssistantAuditOutcome outcome, String result,
            AssistantProviderResponse response, long started) {
        String correlation = RequestContext.CORRELATION_ID.isBound() ? RequestContext.CORRELATION_ID.get() : "unbound";
        String ids = documentId + chunks.stream().map(chunk -> "," + chunk.chunkId()).collect(Collectors.joining());
        boolean providerInvoked = response != null || outcome == AssistantAuditOutcome.PROVIDER_TIMEOUT
                || outcome == AssistantAuditOutcome.PROVIDER_FAILED;
        String flags = safety == null || safety.flags().isEmpty() ? "NONE"
                : safety.flags().stream().map(Enum::name).sorted().collect(Collectors.joining(","));
        try {
            auditService.record(new AssistantAuditRecord(null, subject.accountId(), AssistantAuditRequestKind.GENERATION_REQUEST,
                    outcome, "assistant-document-summary-v1", null, safety == null ? 0 : safety.inputCharacters(),
                    safety == null ? 0 : safety.estimatedInputTokens(), outputTokens, ids, flags,
                    response != null ? response.providerId() : providerInvoked ? generationService.providerId() : "not-invoked",
                    response != null ? response.modelName() : providerInvoked ? generationService.modelName() : "not-invoked", result,
                    response == null ? null : response.text(), response == null ? 0 : response.text().length(),
                    response == null ? null : response.confidenceScore(), "NONE", "NOT_REQUESTED",
                    Math.max(0L, (System.nanoTime() - started) / 1_000_000L), correlation));
            metrics.summary(result, started);
        } catch (AssistantAuditUnavailableException exception) {
            metrics.summary("AUDIT_UNAVAILABLE", started);
            throw exception;
        }
    }

    private void requireDocumentConsent(AssistantSubject subject) {
        try {
            AssistantJournalClient.PersonalizationSnapshot consent = profileClient.personalization(subject);
            if (!consent.consentGranted()
                    || !consent.personalizationEnabled()
                    || consent.allowedContextCategories() == null
                    || !consent.allowedContextCategories().contains("DOCUMENTS")) {
                throw new GroundedDocumentDeniedException();
            }
        } catch (AssistantJournalDeniedException exception) {
            throw new GroundedDocumentDeniedException();
        } catch (AssistantJournalUnavailableException exception) {
            throw new GroundedAnswerUnavailableException();
        }
    }

    private void audit(
            AssistantSubject subject,
            String query,
            AssistantPromptSafetyAssessment safety,
            List<UUID> sourceIds,
            AssistantAuditOutcome outcome,
            String summary,
            int outputCharacters,
            long started,
            int outputTokens,
            AssistantProviderResponse response) {
        String correlationId = RequestContext.CORRELATION_ID.isBound() ? RequestContext.CORRELATION_ID.get() : "unbound";
        boolean providerInvoked = response != null || outcome == AssistantAuditOutcome.PROVIDER_TIMEOUT
                || (outcome == AssistantAuditOutcome.PROVIDER_FAILED && !sourceIds.isEmpty());
        auditService.record(new AssistantAuditRecord(
                null,
                subject.accountId(),
                AssistantAuditRequestKind.GENERATION_REQUEST,
                outcome,
                "assistant-grounded-document-answer-v1",
                query,
                safety.inputCharacters(),
                safety.estimatedInputTokens(),
                Math.max(0, outputTokens),
                contextIds(sourceIds),
                safety.flags().isEmpty() ? "NONE" : safety.flags().stream().map(Enum::name).sorted().collect(Collectors.joining(",")),
                response != null ? response.providerId() : providerInvoked ? generationService.providerId() : "not-invoked",
                response != null ? response.modelName() : providerInvoked ? generationService.modelName() : "not-invoked",
                summary,
                response == null ? null : response.text(),
                outputCharacters,
                response == null ? null : response.confidenceScore(),
                "NONE",
                "NOT_REQUESTED",
                Math.max(0L, (System.nanoTime() - started) / 1_000_000L),
                correlationId));
    }

    private static List<UUID> sourceIds(QdrantVectorStore.SearchResult search) {
        return search.chunks().stream().map(QdrantVectorStore.RetrievedChunk::documentId).distinct().toList();
    }

    private static String contextIds(List<UUID> sourceIds) {
        if (sourceIds.isEmpty()) {
            return "NONE";
        }
        return sourceIds.stream().limit(12).map(UUID::toString).collect(Collectors.joining(","));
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
