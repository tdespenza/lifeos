package com.lifeos.documentvault.retrieval;

import com.lifeos.documentvault.authorization.DocumentVaultAccessService;
import com.lifeos.documentvault.authorization.DocumentVaultAuthenticationFailure;
import com.lifeos.documentvault.authorization.DocumentVaultAuthorizationActions;
import com.lifeos.documentvault.authorization.DocumentVaultAuthorizationDenied;
import com.lifeos.documentvault.authorization.DocumentVaultAuthorizationResource;
import com.lifeos.documentvault.authorization.DocumentVaultSubject;
import com.lifeos.documentvault.domain.VaultDocument;
import com.lifeos.documentvault.domain.VaultDocumentRepository;
import com.lifeos.documentvault.storage.DocumentChunks;
import com.lifeos.documentvault.storage.DocumentSourceText;
import com.lifeos.grpc.document.v1.DocumentCandidate;
import com.lifeos.grpc.document.v1.DocumentEvidenceContract;
import com.lifeos.grpc.document.v1.ResolveCandidatesResponse;
import com.lifeos.grpc.document.v1.VerifiedDocumentExcerpt;
import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.Status;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;

@Service
public class DocumentEvidenceService {

    private static final long MAX_BATCH_SOURCE_BYTES = 64L * 1024 * 1024;

    private final VaultDocumentRepository documents;
    private final DocumentVaultAccessService access;
    private final DocumentSourceText sourceText;
    private final DocumentChunks chunks;
    private final ObservationRegistry observations;

    public DocumentEvidenceService(
            VaultDocumentRepository documents, DocumentVaultAccessService access, DocumentSourceText sourceText,
            DocumentChunks chunks, ObservationRegistry observations) {
        this.documents = documents;
        this.access = access;
        this.sourceText = sourceText;
        this.chunks = chunks;
        this.observations = observations;
    }

    public ResolveCandidatesResponse resolve(String bearer, List<DocumentCandidate> ordered, Deadline deadline) {
        checkTime(deadline);
        DocumentVaultSubject subject = identity("authenticate", () -> access.authenticate(bearer));
        var ids = new HashSet<UUID>();
        for (var candidate : ordered) {
            ids.add(UUID.fromString(candidate.getDocumentId()));
        }
        var scopedDocuments = new HashMap<UUID, VaultDocument>();
        for (var document : load(subject, ids, deadline)) {
            scopedDocuments.put(document.getId(), document);
        }

        // Only current coordinates determine the order in which each source can use the byte budget.
        Map<UUID, List<DocumentCandidate>> byDocument = new LinkedHashMap<>();
        for (var candidate : ordered) {
            UUID id = UUID.fromString(candidate.getDocumentId());
            var document = scopedDocuments.get(id);
            if (document != null && candidate.getIndexedVersion() == document.getVersion()) {
                byDocument.computeIfAbsent(id, ignored -> new ArrayList<>()).add(candidate);
            }
        }
        Map<DocumentCandidate, String> excerpts = new HashMap<>();
        var authorizedSources = new HashMap<UUID, VaultDocument>();
        long remainingBytes = MAX_BATCH_SOURCE_BYTES;
        for (var entry : byDocument.entrySet()) {
            var document = scopedDocuments.get(entry.getKey());
            if (document.getContentLength() > remainingBytes || !allowed(subject, document, deadline)) {
                continue;
            }
            remainingBytes -= document.getContentLength();
            var text = sourceText.read(document, checkTime(deadline));
            Map<String, String> reconstructed = new HashMap<>();
            var requestedChunks = new HashSet<UUID>();
            for (var candidate : entry.getValue()) {
                requestedChunks.add(UUID.fromString(candidate.getChunkId()));
            }
            for (var chunk : chunks.evidence(document, text, requestedChunks)) {
                reconstructed.put(chunk.id().toString(), chunk.text());
            }
            for (var candidate : entry.getValue()) {
                var excerpt = reconstructed.get(candidate.getChunkId());
                if (excerpt != null) {
                    excerpts.put(candidate, excerpt);
                    authorizedSources.put(document.getId(), document);
                }
            }
        }

        // Recheck policy for sources with evidence, then read fresh row versions in one scoped
        // query. No transaction or persistence context is held across storage or Identity calls.
        var rechecked = new HashSet<UUID>();
        for (var document : authorizedSources.values()) {
            if (allowed(subject, document, deadline)) {
                rechecked.add(document.getId());
            }
        }
        var current = new HashMap<String, Long>();
        for (var document : load(subject, rechecked, deadline)) {
            current.put(document.getId().toString(), document.getVersion());
        }
        var eligible = ordered.stream().filter(candidate -> excerpts.containsKey(candidate)
                && current.getOrDefault(candidate.getDocumentId(), -1L) == candidate.getIndexedVersion()).toList();
        int remainingCharacters = DocumentEvidenceContract.MAX_TEXT_CHARACTERS;
        int share = remainingCharacters / Math.max(1, eligible.size());
        var included = new HashSet<DocumentCandidate>();
        // Give each complete passage its share first. Larger windows use the spare capacity in rank order.
        for (var candidate : eligible.stream()
                .sorted(Comparator.comparing(candidate -> excerpts.get(candidate).length() > share)).toList()) {
            int length = excerpts.get(candidate).length();
            if (length <= remainingCharacters) {
                included.add(candidate);
                remainingCharacters -= length;
            }
        }
        var response = ResolveCandidatesResponse.newBuilder();
        for (var candidate : eligible) {
            if (included.contains(candidate)) {
                response.addExcerpts(VerifiedDocumentExcerpt.newBuilder().setSource(candidate)
                        .setText(excerpts.get(candidate)));
            }
        }
        checkTime(deadline);
        return response.build();
    }

    private List<VaultDocument> load(DocumentVaultSubject subject, Set<UUID> ids, Deadline deadline) {
        checkTime(deadline);
        return ids.isEmpty() ? List.of()
                : documents.findByIdInAndOwnerAccountIdAndTenantId(ids, subject.accountId(), subject.tenantId());
    }

    private boolean allowed(DocumentVaultSubject subject, VaultDocument document, Deadline deadline) {
        checkTime(deadline);
        try {
            return identity("authorize", () -> {
                access.authorize(subject, DocumentVaultAuthorizationActions.READ,
                        DocumentVaultAuthorizationResource.fromDocument(document));
                return true;
            });
        } catch (DocumentVaultAuthorizationDenied denied) {
            return false;
        }
    }

    private <T> T identity(String operation, Supplier<T> call) {
        var observation = Observation.start("lifeos.document_vault.evidence.identity", observations)
                .lowCardinalityKeyValue("operation", operation);
        String outcome = "unavailable";
        try (var scope = observation.openScope()) {
            T result = call.get();
            outcome = "success";
            return result;
        } catch (DocumentVaultAuthorizationDenied
                | DocumentVaultAuthenticationFailure denied) {
            outcome = "denied";
            throw denied;
        } finally {
            observation.lowCardinalityKeyValue("outcome", outcome).stop();
        }
    }

    private static Duration checkTime(Deadline deadline) {
        long nanos = deadline.timeRemaining(TimeUnit.NANOSECONDS);
        if (nanos <= 0 || Context.current().isCancelled() || Thread.currentThread().isInterrupted()) {
            throw Status.DEADLINE_EXCEEDED.asRuntimeException();
        }
        return Duration.ofNanos(nanos);
    }
}
