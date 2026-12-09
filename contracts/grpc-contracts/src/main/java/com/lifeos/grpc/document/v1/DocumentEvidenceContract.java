package com.lifeos.grpc.document.v1;

import java.util.HashSet;
import java.util.UUID;

/** Shared authority-independent limits and wire validation for the evidence batch. */
public final class DocumentEvidenceContract {

    public static final int MAX_CANDIDATES = 32;
    public static final int MAX_CHUNK_CHARACTERS = 4096;
    public static final int MAX_TEXT_CHARACTERS = 16_384;
    public static final int MAX_REQUEST_BYTES = 4096;
    public static final int MAX_RESPONSE_BYTES = 65_536;

    private DocumentEvidenceContract() {}

    /** Document Vault assigns each account its own personal document tenant. */
    public static String personalTenantId(UUID accountId) {
        return accountId.toString();
    }

    public static UUID canonicalId(String value) {
        if (value == null || value.length() != 36) {
            throw new IllegalArgumentException("invalid UUID");
        }
        UUID id = UUID.fromString(value);
        if (!id.toString().equals(value)) {
            throw new IllegalArgumentException("invalid UUID");
        }
        return id;
    }

    public static void validateRequest(ResolveCandidatesRequest request) {
        var candidates = request.getCandidatesList();
        if (candidates.isEmpty() || candidates.size() > MAX_CANDIDATES
                || new HashSet<>(candidates).size() != candidates.size()) {
            throw new IllegalArgumentException("invalid evidence batch");
        }
        for (var candidate : candidates) {
            canonicalId(candidate.getDocumentId());
            canonicalId(candidate.getChunkId());
            if (!candidate.hasIndexedVersion() || candidate.getIndexedVersion() < 0) {
                throw new IllegalArgumentException("invalid indexed version");
            }
        }
    }

    public static void validateResponse(ResolveCandidatesRequest request, ResolveCandidatesResponse response) {
        var candidates = request.getCandidatesList();
        int position = 0;
        int remaining = MAX_TEXT_CHARACTERS;
        for (var excerpt : response.getExcerptsList()) {
            while (position < candidates.size() && !candidates.get(position).equals(excerpt.getSource())) {
                position++;
            }
            String text = excerpt.getText();
            if (position == candidates.size() || text.isBlank()
                    || text.length() > MAX_CHUNK_CHARACTERS || text.length() > remaining) {
                throw new IllegalArgumentException("invalid evidence envelope");
            }
            remaining -= text.length();
            position++;
        }
    }
}
