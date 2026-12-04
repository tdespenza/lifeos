package com.lifeos.documentvault.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.lifeos.documentvault.audit.DocumentVaultSecurityAuditService;
import com.lifeos.documentvault.authorization.DocumentVaultAccessService;
import com.lifeos.documentvault.authorization.DocumentVaultSubject;
import com.lifeos.documentvault.config.DocumentVaultServiceProperties;
import com.lifeos.documentvault.domain.VaultDocument;
import com.lifeos.documentvault.domain.VaultDocumentRepository;
import com.lifeos.documentvault.idempotency.DocumentCommandIdempotencyService;
import com.lifeos.documentvault.proof.DocumentProofRequestService;
import com.lifeos.documentvault.storage.DocumentObjectStore;
import com.lifeos.documentvault.storage.QdrantDocumentIndex;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class DocumentEvidenceTest {
    @Test
    void emitsCompleteVersionZeroEvidenceAndRejectsConcurrentUpdateAndMalformedData() {
        UUID account = UUID.randomUUID();
        UUID id = UUID.randomUUID();
        var subject = new DocumentVaultSubject(account, UUID.randomUUID(), "PASSWORD", "a".repeat(64));
        var repository = mock(VaultDocumentRepository.class);
        var store = mock(DocumentObjectStore.class);
        var document = mock(VaultDocument.class);
        when(repository.findByIdAndOwnerAccountIdAndTenantId(id, account, subject.tenantId())).thenReturn(Optional.of(document));
        when(repository.findOwnedVersion(id, account, subject.tenantId())).thenReturn(Optional.of(0L), Optional.of(1L));
        when(document.getId()).thenReturn(id);
        when(document.getOwnerAccountId()).thenReturn(account);
        when(document.getTenantId()).thenReturn(subject.tenantId());
        when(document.getContentType()).thenReturn("text/plain");
        when(document.getObjectReference()).thenReturn("local:opaque:opaque");
        when(document.getChecksumSha256()).thenReturn("a".repeat(64));
        when(document.getContentLength()).thenReturn(4L);
        when(store.read(anyString(), anyLong(), anyString(), anyInt(), any())).thenReturn("text".getBytes(StandardCharsets.UTF_8));
        var service = new DocumentVaultManagementService(repository, store, mock(DocumentVaultAccessService.class),
                mock(DocumentCommandIdempotencyService.class), mock(DocumentVaultSecurityAuditService.class),
                mock(DocumentVaultMetrics.class), new DocumentVaultServiceProperties(), Clock.systemUTC(),
                mock(DocumentProofRequestService.class), mock(QdrantDocumentIndex.class));
        var evidence = service.evidence(subject, id, 4);
        assertThat(evidence.documentVersion()).isZero();
        assertThat(evidence.chunks().getFirst().text()).isEqualTo("text");
        assertThatThrownBy(() -> service.evidence(subject, id, 4)).isInstanceOf(DocumentResourceUnavailableException.class);
        when(store.read(anyString(), anyLong(), anyString(), anyInt(), any())).thenReturn(new byte[] {(byte) 0xff});
        assertThatThrownBy(() -> service.evidence(subject, id, 4)).isInstanceOf(DocumentResourceUnavailableException.class);
        when(document.getContentType()).thenReturn("image/png");
        assertThatThrownBy(() -> service.evidence(subject, id, 4)).isInstanceOf(DocumentResourceUnavailableException.class);
        when(document.getContentType()).thenReturn("text/plain");
        when(repository.findOwnedVersion(id, account, subject.tenantId())).thenReturn(Optional.of(0L));
        String text = "a".repeat(1023) + "😀";
        when(store.read(anyString(), anyLong(), anyString(), anyInt(), any()))
                .thenReturn(text.getBytes(StandardCharsets.UTF_8));
        var split = service.evidence(subject, id, text.length());
        assertThat(split.chunks()).hasSize(2);
        assertThat(split.chunks().get(0).text()).hasSize(1023);
        assertThat(split.chunks().get(1).text()).isEqualTo("😀");
        assertThatThrownBy(() -> service.evidence(subject, id, text.length() - 1))
                .isInstanceOf(DocumentResourceUnavailableException.class);
    }
}
