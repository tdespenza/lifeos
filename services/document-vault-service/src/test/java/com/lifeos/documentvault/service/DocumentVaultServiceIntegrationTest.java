package com.lifeos.documentvault.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.lifeos.documentvault.audit.DocumentVaultSecurityAuditEventRepository;
import com.lifeos.documentvault.authorization.DocumentVaultAccessService;
import com.lifeos.documentvault.authorization.DocumentVaultAuthorizationActions;
import com.lifeos.documentvault.authorization.DocumentVaultAuthorizationDenied;
import com.lifeos.documentvault.authorization.DocumentVaultAuthorizationResource;
import com.lifeos.documentvault.authorization.DocumentVaultSubject;
import com.lifeos.documentvault.domain.DocumentClassification;
import com.lifeos.documentvault.domain.DocumentMetadata;
import com.lifeos.documentvault.domain.DocumentSource;
import com.lifeos.documentvault.domain.VaultDocument;
import com.lifeos.documentvault.domain.VaultDocumentRepository;
import com.lifeos.documentvault.idempotency.DocumentCommandIdempotencyRepository;
import com.lifeos.documentvault.idempotency.DocumentCommandResult;
import com.lifeos.documentvault.idempotency.DocumentVersionConflictException;
import com.lifeos.documentvault.idempotency.DocumentIdempotencyConflictException;
import com.lifeos.documentvault.proof.DocumentProofOutboxEventRepository;
import com.lifeos.documentvault.proof.DocumentProofOutboxTransactions;
import com.lifeos.documentvault.proof.DocumentProofRequestRepository;
import com.lifeos.documentvault.proof.DocumentProofRequestState;
import com.lifeos.documentvault.storage.QdrantDocumentIndex;
import java.util.List;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/** H2 integration coverage for durable retries, ETags, bounded search, and owner scope. */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:document-vault-service-integration;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
    "spring.datasource.driver-class-name=org.h2.Driver",
    "spring.datasource.username=sa",
    "spring.datasource.password=document-vault-integration-password",
    "spring.jpa.hibernate.ddl-auto=validate",
    "spring.flyway.enabled=true",
    "spring.flyway.locations=classpath:db/migration-h2",
    "document-vault.idempotency-secret=integration-idempotency-secret",
    "document-vault.audit-client-fingerprint-secret=integration-audit-secret",
    "document-vault.max-search-catalog-entries=100",
    "document-vault.proof-outbox.relay-enabled=false",
    "identity.workload-token=integration-workload-token"
})
class DocumentVaultServiceIntegrationTest {

    private static final String ACCESS_TOKEN_PROOF =
            "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final Path STORAGE_ROOT = Path.of(
            System.getProperty("java.io.tmpdir"), "lifeos-document-vault-integration-" + UUID.randomUUID());

    @Autowired
    private DocumentVaultManagementService service;

    @MockitoSpyBean
    private VaultDocumentRepository documentRepository;

    @Autowired
    private DocumentCommandIdempotencyRepository idempotencyRepository;

    @Autowired
    private DocumentVaultSecurityAuditEventRepository auditRepository;

    @Autowired
    private DocumentProofRequestRepository proofRequestRepository;

    @Autowired
    private DocumentProofOutboxEventRepository proofOutboxRepository;

    @Autowired
    private DocumentProofOutboxTransactions proofOutboxTransactions;

    @MockitoBean
    private DocumentVaultAccessService accessService;

    @MockitoBean
    private QdrantDocumentIndex index;

    private DocumentVaultSubject subject;

    @DynamicPropertySource
    static void localStorage(DynamicPropertyRegistry registry) {
        registry.add("document-vault.storage.local-root", () -> STORAGE_ROOT.toString());
    }

    @BeforeEach
    void setUp() {
        auditRepository.deleteAll();
        proofOutboxRepository.deleteAll();
        proofRequestRepository.deleteAll();
        idempotencyRepository.deleteAll();
        documentRepository.deleteAll();
        subject = subject();
        when(index.search(any(), any(), any())).thenReturn(
                new QdrantDocumentIndex.SearchResult(QdrantDocumentIndex.Status.DISABLED, List.of(), false));
    }

    @Test
    void matchingUploadReplayReturnsOriginalSnapshotAfterMetadataChanges() {
        DocumentMetadata initial = metadata("Travel receipt", DocumentSource.UPLOAD);
        DocumentCommandResult created = upload(subject, initial, "document-upload-replay");

        DocumentCommandResult updated = service.updateMetadata(
                subject,
                created.document().id(),
                created.document().version(),
                metadata("Travel receipt categorized", DocumentSource.IMPORT),
                "document-metadata-update");
        DocumentCommandResult replay = upload(subject, initial, "document-upload-replay");

        assertThat(created.replayed()).isFalse();
        assertThat(updated.document().version()).isEqualTo(1L);
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.document()).isEqualTo(created.document());
        assertThat(documentRepository.count()).isEqualTo(1L);
        assertThat(idempotencyRepository.count()).isEqualTo(2L);
    }

    @Test
    void rejectsStaleMetadataVersionWithoutLeavingAPendingReservation() {
        DocumentCommandResult created = upload(subject, metadata("Bank statement", DocumentSource.UPLOAD), "document-create");
        service.updateMetadata(
                subject,
                created.document().id(),
                0L,
                metadata("Bank statement 2026", DocumentSource.SCANNER),
                "document-update-current");

        assertThatThrownBy(() -> service.updateMetadata(
                        subject,
                        created.document().id(),
                        0L,
                        metadata("Bank statement stale", DocumentSource.IMPORT),
                        "document-update-stale"))
                .isInstanceOf(DocumentVersionConflictException.class);

        assertThat(idempotencyRepository.count()).isEqualTo(2L);
    }

    @Test
    void searchesOnlyTheAuthenticatedOwnersDocumentsWithABoundedPage() {
        upload(subject, metadata("Travel itinerary", DocumentSource.UPLOAD), "owner-travel-one");
        upload(subject, metadata("Travel receipt", DocumentSource.UPLOAD), "owner-travel-two");
        DocumentVaultSubject other = subject();
        DocumentCommandResult otherDocument = upload(other, metadata("Travel private", DocumentSource.UPLOAD), "other-travel");

        DocumentSearchPage page = service.search(subject, new DocumentSearchQuery("travel", 0, 1));

        assertThat(page.results()).hasSize(1);
        assertThat(page.hasNext()).isTrue();
        assertThat(page.results()).extracting(DocumentSearchResult::id).doesNotContain(otherDocument.document().id());
        assertThat(page.results().getFirst().relevance()).isGreaterThanOrEqualTo(60);
    }

    @Test
    void verifiesVectorCandidatesAgainstOwnerTenantAndVersionBeforeRanking() {
        var owned = upload(subject, metadata("Unrelated title", DocumentSource.UPLOAD), "vector-owned");
        var wrongTenant = seed(UUID.randomUUID(), subject.accountId(), "other-tenant", "Needle", "", Instant.EPOCH);
        var wrongOwner = seed(UUID.randomUUID(), UUID.randomUUID(), subject.tenantId(), "Needle", "", Instant.EPOCH);
        when(index.search(any(), any(), any())).thenReturn(new QdrantDocumentIndex.SearchResult(
                QdrantDocumentIndex.Status.AVAILABLE, List.of(
                        new QdrantDocumentIndex.Candidate(owned.document().id(), owned.document().version(), 0.5),
                        new QdrantDocumentIndex.Candidate(owned.document().id(), owned.document().version(), 0.9),
                        new QdrantDocumentIndex.Candidate(wrongTenant.getId(), wrongTenant.getVersion(), 1.0),
                        new QdrantDocumentIndex.Candidate(wrongOwner.getId(), wrongOwner.getVersion(), 1.0),
                        new QdrantDocumentIndex.Candidate(UUID.randomUUID(), 0, 1.0),
                        new QdrantDocumentIndex.Candidate(owned.document().id(), owned.document().version() + 1, 1.0)), false));
        DocumentSearchPage page = service.search(subject, new DocumentSearchQuery("needle", 0, 20));
        assertThat(page.results()).hasSize(1);
        assertThat(page.results().getFirst().id()).isEqualTo(owned.document().id());
        assertThat(page.results().getFirst().vectorScore()).isEqualTo(0.9);
        assertThat(page.results().getFirst().matchSources()).containsExactly("VECTOR");
        assertThat(page.indexFreshness()).isEqualTo("UNKNOWN");
    }

    @Test
    void deniedSearchStopsBeforeEitherRepositoryReadOrTheVectorRequest() {
        doThrow(new DocumentVaultAuthorizationDenied()).when(accessService).authorize(
                subject, DocumentVaultAuthorizationActions.SEARCH, DocumentVaultAuthorizationResource.forCollection(subject));

        assertThatThrownBy(() -> service.search(subject, new DocumentSearchQuery("needle", 0, 20)))
                .isInstanceOf(DocumentVaultAuthorizationDenied.class);
        verify(documentRepository, never()).findByOwnerAccountIdAndTenantIdOrderByUpdatedAtDescIdAsc(any(), any(), any());
        verify(documentRepository, never()).findByIdInAndOwnerAccountIdAndTenantId(any(), any(), any());
        verify(index, never()).search(any(), any(), any());
    }

    @Test
    void unavailableVectorSearchPreservesAnExistingContentOnlyMatchInABoundedCatalog() {
        // Persisted v1 HMAC for "archivedneedle" with the test datasource's idempotency secret.
        String legacyDigest = ";c0400c015076fb03c1a712b0ab23ec0d26cf2e4baf33b2d391a50f710a6eedee;";
        var owned = seed(UUID.randomUUID(), subject.accountId(), subject.tenantId(), "Report", legacyDigest, Instant.EPOCH);
        seed(UUID.randomUUID(), subject.accountId(), "other-tenant", "Archivedneedle", legacyDigest, Instant.EPOCH);
        seed(UUID.randomUUID(), UUID.randomUUID(), subject.tenantId(), "Archivedneedle", legacyDigest, Instant.EPOCH);
        when(index.search(any(), any(), any())).thenReturn(
                new QdrantDocumentIndex.SearchResult(QdrantDocumentIndex.Status.UNAVAILABLE, List.of(), false));

        var page = service.search(subject, new DocumentSearchQuery("archivedneedle", 0, 20));

        assertThat(page.vectorStatus()).isEqualTo(QdrantDocumentIndex.Status.UNAVAILABLE);
        assertThat(page.results()).singleElement().satisfies(result -> {
            assertThat(result.id()).isEqualTo(owned.getId());
            assertThat(result.matchSources()).containsExactly("CONTENT_TOKEN");
        });
        verify(documentRepository).findByOwnerAccountIdAndTenantIdOrderByUpdatedAtDescIdAsc(
                subject.accountId(), subject.tenantId(), PageRequest.of(0, 101));
        verify(documentRepository, never()).findByIdInAndOwnerAccountIdAndTenantId(any(), any(), any());
    }

    @Test
    void ranksLexicalAndVectorMatchesBeforePaginating() {
        var lexical = upload(subject, metadata("Travel notes", DocumentSource.UPLOAD), "rank-lexical");
        var overlap = upload(subject, metadata("Travel receipt", DocumentSource.UPLOAD), "rank-overlap");
        var vectorOnly = upload(subject, new DocumentMetadata("Other", List.of(),
                Instant.parse("2026-08-18T12:00:00Z"), DocumentSource.UPLOAD, DocumentClassification.PRIVATE), "rank-vector");
        when(index.search(any(), any(), any())).thenReturn(new QdrantDocumentIndex.SearchResult(
                QdrantDocumentIndex.Status.AVAILABLE, List.of(
                        new QdrantDocumentIndex.Candidate(overlap.document().id(), overlap.document().version(), 0.2),
                        new QdrantDocumentIndex.Candidate(vectorOnly.document().id(), vectorOnly.document().version(), 0.9)), false));
        var first = service.search(subject, new DocumentSearchQuery("travel", 0, 1));
        var second = service.search(subject, new DocumentSearchQuery("travel", 1, 1));
        var third = service.search(subject, new DocumentSearchQuery("travel", 2, 1));
        assertThat(first.results().getFirst().id()).isEqualTo(overlap.document().id());
        assertThat(first.results().getFirst().matchSources()).contains("METADATA", "VECTOR");
        assertThat(first.hasNext()).isTrue();
        assertThat(second.results().getFirst().id()).isEqualTo(lexical.document().id());
        assertThat(third.results().getFirst().id()).isEqualTo(vectorOnly.document().id());
        assertThat(third.results().getFirst().relevance()).isEqualTo(20);
        assertThat(third.hasNext()).isFalse();
    }

    @Test
    void equalScoresUseUpdateTimeThenIdEvenWhenCandidateOrderChanges() {
        var lower = seed(new UUID(0, 15), subject.accountId(), subject.tenantId(), "Lower", "", Instant.EPOCH);
        var higher = seed(new UUID(0, 16), subject.accountId(), subject.tenantId(), "Higher", "", Instant.EPOCH);
        var newer = seed(new UUID(0, 17), subject.accountId(), subject.tenantId(), "Newer", "", Instant.EPOCH.plusSeconds(1));
        var candidates = List.of(higher, lower, newer).stream()
                .map(document -> new QdrantDocumentIndex.Candidate(document.getId(), document.getVersion(), 0.8))
                .toList();
        when(index.search(any(), any(), any())).thenReturn(
                new QdrantDocumentIndex.SearchResult(QdrantDocumentIndex.Status.AVAILABLE, candidates, false),
                new QdrantDocumentIndex.SearchResult(QdrantDocumentIndex.Status.AVAILABLE, candidates.reversed(), false));

        for (int page = 0; page < 3; page++) {
            assertThat(service.search(subject, new DocumentSearchQuery("needle", page, 1)).results())
                    .extracting(DocumentSearchResult::id).containsExactly(List.of(newer, lower, higher).get(page).getId());
        }
    }

    @Test
    void proofRequestIsDurableExactlyOnceAndReplaysTheOriginalSnapshot() {
        DocumentCommandResult created = upload(subject, metadata("Proof candidate", DocumentSource.UPLOAD), "proof-document");

        var first = service.requestProof(subject, created.document().id(), "proof-request-key");
        var replay = service.requestProof(subject, created.document().id(), "proof-request-key");

        assertThat(first.replayed()).isFalse();
        assertThat(first.state()).isEqualTo(DocumentProofRequestState.REQUESTED);
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.requestId()).isEqualTo(first.requestId());
        assertThat(proofRequestRepository.count()).isEqualTo(1L);
        assertThat(proofOutboxRepository.count()).isEqualTo(1L);
        assertThat(proofOutboxRepository.findAll().getFirst().getEventType())
                .isEqualTo("com.lifeos.document.proof.requested.v1");
        assertThat(proofOutboxRepository.findAll().getFirst().getPayloadJson())
                .contains("com.lifeos.document.proof.requested.v1")
                .contains(first.requestId().toString());

        var claimed = proofOutboxTransactions.claimBatch();
        assertThat(claimed).hasSize(1);
        assertThat(claimed.getFirst().topic()).isEqualTo("lifeos.document.proof.requested.v1");
        assertThat(claimed.getFirst().partitionKey()).startsWith("document/");
        assertThat(proofOutboxTransactions.rescheduleOrDeadLetter(claimed.getFirst())).isTrue();

        DocumentCommandResult secondDocument = upload(
                subject, metadata("Second proof candidate", DocumentSource.UPLOAD), "proof-document-two");
        assertThatThrownBy(() -> service.requestProof(subject, secondDocument.document().id(), "proof-request-key"))
                .isInstanceOf(DocumentIdempotencyConflictException.class);
        assertThat(proofRequestRepository.count()).isEqualTo(1L);
    }

    private DocumentCommandResult upload(DocumentVaultSubject owner, DocumentMetadata metadata, String idempotencyKey) {
        return service.upload(
                owner,
                new ByteArrayInputStream("%PDF-1.7\nprotected document".getBytes(StandardCharsets.US_ASCII)),
                "application/pdf",
                metadata,
                idempotencyKey);
    }

    private VaultDocument seed(UUID id, UUID owner, String tenant, String title, String digests, Instant updatedAt) {
        return documentRepository.saveAndFlush(new VaultDocument(
                id, owner, tenant, "local:" + id + ":" + UUID.randomUUID(), "a".repeat(64), 4, "text/plain",
                metadata(title, DocumentSource.UPLOAD), digests, updatedAt));
    }

    private static DocumentMetadata metadata(String title, DocumentSource source) {
        return new DocumentMetadata(
                title,
                java.util.List.of("finance", "travel"),
                Instant.parse("2026-08-18T12:00:00Z"),
                source,
                DocumentClassification.PRIVATE);
    }

    private static DocumentVaultSubject subject() {
        return new DocumentVaultSubject(UUID.randomUUID(), UUID.randomUUID(), "password", ACCESS_TOKEN_PROOF);
    }
}
