package com.lifeos.documentvault.storage;

import com.lifeos.documentvault.domain.VaultDocument;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import java.time.Duration;
import org.springframework.stereotype.Component;

@Component
public class DocumentSourceText {

    private final DocumentObjectStore objects;
    private final ObservationRegistry observations;

    public DocumentSourceText(DocumentObjectStore objects, ObservationRegistry observations) {
        this.objects = objects;
        this.observations = observations;
    }

    public SearchableDocumentText read(VaultDocument document, Duration timeout) {
        var observation = Observation.start("lifeos.document_vault.source_storage", observations);
        String outcome = "unavailable";
        try (var scope = observation.openScope()) {
            var text = objects.readSearchableText(
                    document.getObjectReference(), DocumentContentType.requireAllowed(document.getContentType()),
                    document.getContentLength(), document.getChecksumSha256(), timeout);
            outcome = "success";
            return text;
        } finally {
            observation.lowCardinalityKeyValue("outcome", outcome).stop();
        }
    }
}
