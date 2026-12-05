package com.lifeos.documentvault.storage;

import com.lifeos.documentvault.config.QdrantDocumentProperties;
import com.lifeos.documentvault.domain.VaultDocument;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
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
        int size = properties.getMaxChunkCharacters();
        List<Chunk> chunks = new ArrayList<>();
        for (int offset = 0, number = 0;
                offset < text.length() && number < properties.getMaxChunksPerDocument();
                offset += size, number++) {
            String excerpt = text.substring(offset, Math.min(text.length(), offset + size)).strip();
            if (!excerpt.isBlank()) {
                UUID id = UUID.nameUUIDFromBytes((document.getId() + ":" + document.getVersion() + ":" + number)
                        .getBytes(StandardCharsets.UTF_8));
                chunks.add(new Chunk(id, excerpt));
            }
        }
        return List.copyOf(chunks);
    }

    public record Chunk(UUID id, String text) {
        @Override
        public String toString() {
            return "Chunk[redacted]";
        }
    }
}
