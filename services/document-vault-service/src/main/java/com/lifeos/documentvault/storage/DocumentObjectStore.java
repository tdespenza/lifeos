package com.lifeos.documentvault.storage;

import java.io.InputStream;
import java.time.Duration;
import java.util.UUID;

/**
 * Object storage boundary. No method accepts a client filename or path, and Postgres receives only
 * the resulting opaque reference plus verified content facts.
 */
public interface DocumentObjectStore {

    StagedDocumentObject stage(
            InputStream content, DocumentContentType contentType, long maxBytes, Duration deadline);

    StoredDocumentObject promote(StagedDocumentObject staged, UUID documentId);

    /** Reads an entire bounded object only after validating its length and digest. */
    default byte[] read(String objectReference, long expectedLength, String checksumSha256,
            int maxBytes, Duration deadline) {
        throw new DocumentObjectStorageException();
    }

    void discard(StagedDocumentObject staged);

    void delete(String objectReference);
}
