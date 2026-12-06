package com.lifeos.documentvault.storage;

import com.lifeos.documentvault.config.QdrantDocumentProperties;
import com.lifeos.documentvault.domain.VaultDocument;
import com.lifeos.grpc.document.v1.DocumentDateEvidence;
import com.lifeos.grpc.document.v1.DocumentEvidenceContract;
import java.nio.charset.StandardCharsets;
import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** The same versioned coordinates are used by projection and evidence reconstruction. */
@Component
public class DocumentChunks {

    private final QdrantDocumentProperties properties;

    public DocumentChunks(QdrantDocumentProperties properties) {
        this.properties = properties;
    }

    public List<Chunk> partition(VaultDocument document, String text) {
        return coordinates(document, text).stream()
                .map(range -> new Chunk(range.id(), text.substring(range.start(), range.end()).strip()))
                .toList();
    }

    /** Verify complete sentences from the stored text while retaining the indexed coordinates. */
    public List<Chunk> evidence(VaultDocument document, SearchableDocumentText projection, Set<UUID> requested) {
        String text = projection.text();
        var sentences = BreakIterator.getSentenceInstance(Locale.ROOT);
        sentences.setText(text);
        var result = new ArrayList<Chunk>();
        // Indexed ranges are ordered, so both edges share one forward sentence scan.
        int boundary = sentences.first();
        int previous = boundary;
        int beforePrevious = boundary;
        for (var range : coordinates(document, text)) {
            if (!requested.contains(range.id())) {
                continue;
            }
            while (boundary < range.start()) {
                beforePrevious = previous;
                previous = boundary;
                boundary = sentences.next();
            }
            int innerStart = boundary;
            int start = boundary == range.start() ? boundary : previous;
            int contextStart = boundary == range.start() ? previous : beforePrevious;
            while (boundary < range.end()) {
                beforePrevious = previous;
                previous = boundary;
                boundary = sentences.next();
            }
            int end = boundary;
            // The iterator reports a final boundary even when extraction stopped mid-sentence.
            if (projection.truncated() && end == text.length()) {
                end = previous;
            }
            if (end - start > DocumentEvidenceContract.MAX_CHUNK_CHARACTERS) {
                start = innerStart;
                end = Math.min(end, boundary == range.end() ? boundary : previous);
                contextStart = start;
            }
            if (start < end) {
                String excerpt = text.substring(start, end).strip();
                if (!excerpt.isEmpty()) {
                    // A referring date or correction needs its antecedent in the same evidence window.
                    if (contextStart < start && end - contextStart <= DocumentEvidenceContract.MAX_CHUNK_CHARACTERS
                            && (DocumentDateEvidence.REFERRING_DATE.matcher(excerpt).lookingAt()
                                    || DocumentDateEvidence.CORRECTION.matcher(excerpt).lookingAt())) {
                        excerpt = text.substring(contextStart, end).strip();
                    }
                    result.add(new Chunk(range.id(), excerpt));
                }
            }
        }
        return List.copyOf(result);
    }

    private List<ChunkRange> coordinates(VaultDocument document, String text) {
        int size = properties.getMaxChunkCharacters();
        var ranges = new ArrayList<ChunkRange>();
        for (int offset = 0, number = 0;
                offset < text.length() && number < properties.getMaxChunksPerDocument();
                offset += size, number++) {
            int end = Math.min(text.length(), offset + size);
            if (!text.substring(offset, end).isBlank()) {
                UUID id = UUID.nameUUIDFromBytes((document.getId() + ":" + document.getVersion() + ":" + number)
                        .getBytes(StandardCharsets.UTF_8));
                ranges.add(new ChunkRange(id, offset, end));
            }
        }
        return ranges;
    }

    private record ChunkRange(UUID id, int start, int end) {}

    public record Chunk(UUID id, String text) {
        @Override
        public String toString() {
            return "Chunk[redacted]";
        }
    }
}
