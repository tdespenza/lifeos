package com.lifeos.assistant.retrieval;

import com.lifeos.assistant.audit.AssistantAuditOutcome;
import com.lifeos.assistant.audit.AssistantAuditRecord;
import com.lifeos.assistant.audit.AssistantAuditRequestKind;
import com.lifeos.assistant.audit.AssistantAuditService;
import com.lifeos.assistant.authorization.AssistantSubject;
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
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/** Answers grounded questions from verified Vault excerpts and handles the separate summary flow. */
@Service
public class GroundedQuestionService {

    private static final String INSUFFICIENT =
            "I could not find enough indexed evidence in your documents to answer that safely.";
    private static final String EXCERPT_LIMITATION =
            "Verified excerpts from your documents follow. There may be insufficient evidence to answer the entire question.";

    private static final String DATE_UNCERTAINTY =
            "Verified excerpts from your documents follow. It is unclear which date applies.";

    private final QdrantVectorStore vectorStore;
    private final AssistantVaultEvidenceClient vault;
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
            AssistantJournalClient profileClient,
            AssistantVaultEvidenceClient vault) {
        this.vectorStore = vectorStore;
        this.vault = vault;
        this.safetyService = safetyService;
        this.generationService = generationService;
        this.auditService = auditService;
        this.properties = properties;
        this.profileClient = profileClient;
    }

    public GroundedAnswer answer(
            AssistantSubject subject, String bearer, String query, Integer requestedOutputTokens, int limit) {
        long started = System.nanoTime();
        requireDocumentConsent(subject);
        AssistantPromptSafetyAssessment safety = safetyService.assess(query);
        if (safety.disposition() != AssistantPromptDisposition.SAFE) {
            throw new GroundedAnswerUnavailableException();
        }
        int outputTokens = requestedOutputTokens == null ? properties.getMaxOutputTokens() : requestedOutputTokens;
        if (outputTokens < 1 || outputTokens > properties.getMaxOutputTokens()) {
            throw new GroundedAnswerUnavailableException();
        }

        var question = new GroundedExcerptSelection(query);
        var matches = new LinkedHashSet<Citation>();
        try {
            var candidates = vectorStore.search(subject.accountId(), query, limit);
            for (var excerpt : vault.resolve(bearer, candidates)) {
                UUID documentId = UUID.fromString(excerpt.getSource().getDocumentId());
                for (var assertion : question.assertions(excerpt.getText())) {
                    matches.add(new Citation(documentId, assertion));
                }
            }
        } catch (GroundedAnswerUnavailableException exception) {
            audit(subject, query, safety, List.of(), AssistantAuditOutcome.PROVIDER_FAILED,
                    "NOT_GENERATED", 0, started);
            throw exception;
        }

        var superseded = new LinkedHashSet<Passage>();
        for (var citation : matches) {
            String earlier = citation.assertion().replaces();
            if (earlier != null) {
                superseded.add(new Passage(citation.documentId(), earlier));
            }
        }
        matches.removeIf(citation -> superseded.contains(new Passage(citation.documentId(), citation.assertion().text())));

        var dateAssertions = new LinkedHashMap<Map<Set<String>, Set<String>>, Citation>();
        var datesByScope = new LinkedHashMap<Set<String>, Set<Set<String>>>();
        for (var citation : matches) {
            var dates = citation.assertion().dates();
            if (!dates.isEmpty()) {
                dateAssertions.merge(dates, citation, GroundedQuestionService::preferredDateCitation);
                dates.forEach((scope, values) ->
                        datesByScope.computeIfAbsent(scope, ignored -> new LinkedHashSet<>()).add(values));
            }
        }
        // Unscoped assertions can apply to any region. Disjoint explicit scopes can coexist.
        var unscoped = datesByScope.getOrDefault(Set.of(), Set.of());
        var disputedScopes = new LinkedHashSet<Set<String>>();
        datesByScope.forEach((scope, values) -> {
            if (values.size() > 1 || (!unscoped.isEmpty() && !unscoped.equals(values))) {
                disputedScopes.add(scope);
            }
        });
        boolean conflictingDates = !disputedScopes.isEmpty();
        boolean uncertainDate = conflictingDates || datesByScope.values().stream()
                .flatMap(Set::stream).anyMatch(values -> values.size() > 1);
        var content = new StringBuilder(uncertainDate ? DATE_UNCERTAINTY : EXCERPT_LIMITATION);
        boolean hasCorrection = dateAssertions.values().stream().anyMatch(citation -> citation.assertion().correction());
        Collection<Citation> selected = matches;
        if (conflictingDates) {
            selected = dateAssertions.values().stream().filter(citation -> citation.assertion().dates().keySet().stream()
                    .anyMatch(scope -> scope.isEmpty() || disputedScopes.contains(scope))).toList();
        } else if (hasCorrection) {
            selected = dateAssertions.values();
        }
        var cited = new LinkedHashSet<UUID>();
        for (var citation : selected) {
            String label = "\n\n[Source " + citation.documentId() + "]\n";
            String assertion = citation.assertion().text();
            if (content.length() + label.length() + assertion.length() > outputTokens * 4) {
                if (conflictingDates) {
                    cited.clear();
                    break;
                }
                continue;
            }
            content.append(label).append(assertion);
            cited.add(citation.documentId());
        }
        List<UUID> sourceIds = List.copyOf(cited);
        if (sourceIds.isEmpty()) {
            if (!matches.isEmpty()) {
                audit(subject, query, safety, List.of(), AssistantAuditOutcome.OUTPUT_LIMIT_REJECTED,
                        "EXCERPT_BUDGET_TOO_SMALL", 0, started);
                throw new GroundedAnswerBudgetTooSmallException();
            }
            audit(subject, query, safety, List.of(), AssistantAuditOutcome.ALLOWED, "INSUFFICIENT_EVIDENCE", 0, started);
            return new GroundedAnswer(INSUFFICIENT, List.of(), false, true, "NONE", "NONE", null);
        }
        String answer = content.toString();
        audit(subject, query, safety, sourceIds, AssistantAuditOutcome.ALLOWED,
                "VERIFIED_EXCERPTS", answer.length(), started, answer);
        return new GroundedAnswer(answer, sourceIds, false, false, "NONE", "NONE", null);
    }

    private static Citation preferredDateCitation(Citation first, Citation second) {
        if (first.assertion().correction() != second.assertion().correction()) {
            return first.assertion().correction() ? first : second;
        }
        return first.assertion().text().length() <= second.assertion().text().length() ? first : second;
    }

    private record Passage(UUID documentId, String text) {}

    private record Citation(UUID documentId, GroundedExcerptSelection.Assertion assertion) {}

    public DocumentSummary summarize(AssistantSubject subject, UUID documentId, Integer requestedOutputTokens) {
        long started = System.nanoTime();
        requireDocumentConsent(subject);
        QdrantVectorStore.SearchResult search = vectorStore.fetchDocument(subject.accountId(), documentId);
        if (!search.available() || search.chunks().isEmpty()) {
            throw new GroundedAnswerUnavailableException();
        }
        long version = search.chunks().stream()
                .mapToLong(QdrantVectorStore.RetrievedChunk::documentVersion)
                .max()
                .orElse(0L);
        List<QdrantVectorStore.RetrievedChunk> chunks = search.chunks().stream()
                .filter(chunk -> chunk.documentId().equals(documentId))
                .filter(chunk -> chunk.documentVersion() == version)
                .limit(8)
                .toList();
        if (version < 0L || chunks.isEmpty()) {
            throw new GroundedAnswerUnavailableException();
        }
        String context = chunks.stream()
                .map(chunk -> "[document=" + chunk.documentId() + ",chunk=" + chunk.chunkId() + "] " + chunk.snippet())
                .collect(Collectors.joining("\n"));
        int outputTokens = requestedOutputTokens == null ? properties.getMaxOutputTokens() : requestedOutputTokens;
        if (outputTokens < 1 || outputTokens > properties.getMaxOutputTokens()) {
            throw new GroundedAnswerUnavailableException();
        }
        AssistantPromptSafetyAssessment safety = safetyService.assess("Summarize document " + documentId);
        AssistantProviderResponse response;
        try {
            response = generationService.generate(new AssistantProviderRequest(
                    "assistant-document-summary-v1",
                    com.lifeos.assistant.conversation.AssistantConversationPurpose.GENERAL,
                    "Summarize only the document evidence below. Do not infer missing facts.\n" + context,
                    outputTokens));
        } catch (AssistantProviderNotConfiguredException exception) {
            audit(subject, documentId.toString(), safety, List.of(documentId), AssistantAuditOutcome.PROVIDER_NOT_CONFIGURED,
                    "NOT_GENERATED", 0, started, null);
            throw exception;
        } catch (AssistantProviderTimeoutException | AssistantProviderBusyException exception) {
            audit(subject, documentId.toString(), safety, List.of(documentId), AssistantAuditOutcome.PROVIDER_TIMEOUT,
                    "NOT_GENERATED", 0, started, null);
            throw exception;
        } catch (AssistantProviderFailureException exception) {
            audit(subject, documentId.toString(), safety, List.of(documentId), AssistantAuditOutcome.PROVIDER_FAILED,
                    "NOT_GENERATED", 0, started, null);
            throw exception;
        }
        List<UUID> chunkIds = chunks.stream().map(QdrantVectorStore.RetrievedChunk::chunkId).toList();
        audit(subject, documentId.toString(), safety, List.of(documentId), AssistantAuditOutcome.ALLOWED,
                "DOCUMENT_SUMMARY", response.text().length(), started, response.text());
        return new DocumentSummary(
                documentId,
                version,
                chunkIds,
                response.text(),
                response.providerId(),
                response.modelName(),
                response.confidenceScore());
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
            long started) {
        audit(subject, query, safety, sourceIds, outcome, summary, outputCharacters, started, null);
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
            String outputForFingerprintOnly) {
        String correlationId = RequestContext.CORRELATION_ID.isBound() ? RequestContext.CORRELATION_ID.get() : "unbound";
        auditService.record(new AssistantAuditRecord(
                null,
                subject.accountId(),
                AssistantAuditRequestKind.GENERATION_REQUEST,
                outcome,
                "assistant-grounded-document-answer-v1",
                query,
                safety.inputCharacters(),
                safety.estimatedInputTokens(),
                properties.getMaxOutputTokens(),
                contextIds(sourceIds),
                safety.flags().isEmpty() ? "NONE" : safety.flags().stream().map(Enum::name).sorted().collect(Collectors.joining(",")),
                "not-invoked",
                "not-invoked",
                summary,
                outputForFingerprintOnly,
                outputCharacters,
                null,
                "NONE",
                "NOT_REQUESTED",
                Math.max(0L, (System.nanoTime() - started) / 1_000_000L),
                correlationId));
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
