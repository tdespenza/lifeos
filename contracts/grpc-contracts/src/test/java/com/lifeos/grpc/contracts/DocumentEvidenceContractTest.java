package com.lifeos.grpc.contracts;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.lifeos.grpc.document.v1.DocumentCandidate;
import com.lifeos.grpc.document.v1.DocumentEvidenceContract;
import com.lifeos.grpc.document.v1.ResolveCandidatesRequest;
import com.lifeos.grpc.document.v1.ResolveCandidatesResponse;
import com.lifeos.grpc.document.v1.VerifiedDocumentExcerpt;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class DocumentEvidenceContractTest {

    @Test
    void zeroVersionHasPresenceAndResponseMustStayWithinRequestedCoordinates() {
        var source = candidate();
        var other = candidate();
        var request = ResolveCandidatesRequest.newBuilder().addCandidates(source).build();

        assertDoesNotThrow(() -> DocumentEvidenceContract.validateRequest(request));
        assertThrows(IllegalArgumentException.class, () -> DocumentEvidenceContract.validateRequest(
                request.toBuilder().setCandidates(0, source.toBuilder().clearIndexedVersion()).build()));
        assertThrows(IllegalArgumentException.class, () -> DocumentEvidenceContract.validateRequest(
                request.toBuilder().addCandidates(source).build()));

        var response = ResolveCandidatesResponse.newBuilder().addExcerpts(
                VerifiedDocumentExcerpt.newBuilder().setSource(source).setText("private excerpt")).build();
        assertDoesNotThrow(() -> DocumentEvidenceContract.validateResponse(request, response));
        assertThrows(IllegalArgumentException.class, () -> DocumentEvidenceContract.validateResponse(
                request, response.toBuilder().setExcerpts(0, response.getExcerpts(0).toBuilder().setSource(other)).build()));
        assertThrows(IllegalArgumentException.class, () -> DocumentEvidenceContract.validateResponse(
                request, response.toBuilder().addExcerpts(response.getExcerpts(0)).build()));
    }

    @Test
    void rejectsUnboundedBatchesAndAggregateText() {
        var request = ResolveCandidatesRequest.newBuilder();
        var response = ResolveCandidatesResponse.newBuilder();
        for (int i = 0; i <= DocumentEvidenceContract.MAX_CANDIDATES; i++) {
            var candidate = candidate();
            request.addCandidates(candidate);
            response.addExcerpts(VerifiedDocumentExcerpt.newBuilder().setSource(candidate)
                    .setText("x".repeat(DocumentEvidenceContract.MAX_CHUNK_CHARACTERS)));
        }
        assertThrows(IllegalArgumentException.class, () -> DocumentEvidenceContract.validateRequest(request.build()));
        assertThrows(IllegalArgumentException.class, () -> DocumentEvidenceContract.validateResponse(
                request.build(), response.build()));
    }

    private static DocumentCandidate candidate() {
        return DocumentCandidate.newBuilder().setIndexedVersion(0)
                .setDocumentId(UUID.randomUUID().toString())
                .setChunkId(UUID.randomUUID().toString()).build();
    }
}
