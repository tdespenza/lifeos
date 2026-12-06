package com.lifeos.documentvault.api;

import com.lifeos.documentvault.authorization.DocumentVaultAuthorizationDenied;
import com.lifeos.documentvault.authorization.DocumentVaultSubject;
import com.lifeos.documentvault.service.DocumentResourceUnavailableException;
import com.lifeos.documentvault.service.DocumentVaultManagementService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Workload-authenticated, owner-authorized complete document evidence. */
@RestController
public class AssistantDocumentEvidenceController {
    private final DocumentVaultManagementService service;
    private final String identity;
    private final String token;

    public AssistantDocumentEvidenceController(DocumentVaultManagementService service,
            @Value("${document-vault.assistant-projection.workload-identity:ai-assistant-service}") String identity,
            @Value("${document-vault.assistant-projection.workload-token:}") String token) {
        this.service = service;
        this.identity = identity;
        this.token = token;
    }

    @PostMapping("/api/v1/internal/assistant/document-evidence")
    public DocumentVaultManagementService.DocumentEvidence evidence(
            @RequestHeader(value = "X-LifeOS-Workload-Identity", required = false) String workloadIdentity,
            @RequestHeader(value = "X-LifeOS-Workload-Token", required = false) String workloadToken,
            @Valid @RequestBody EvidenceRequest request) {
        if (identity.isBlank() || token.isBlank() || !same(identity, workloadIdentity) || !same(token, workloadToken)) {
            throw new WorkloadUnauthorized();
        }
        return service.evidence(new DocumentVaultSubject(request.subjectId(), request.sessionId(),
                request.authenticationMethod(), request.accessTokenProof()), request.documentId(), request.maxCharacters());
    }

    @ExceptionHandler(WorkloadUnauthorized.class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    public void unauthorized() {}

    @ExceptionHandler({DocumentVaultAuthorizationDenied.class, DocumentResourceUnavailableException.class})
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public void unavailable() {}

    private static boolean same(String expected, String actual) {
        return actual != null && MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8));
    }

    public record EvidenceRequest(@NotNull UUID subjectId, @NotNull UUID sessionId,
            @NotBlank String authenticationMethod, @NotBlank @Pattern(regexp = "[0-9a-f]{64}") String accessTokenProof,
            @NotNull UUID documentId, @Min(1) @Max(8192) int maxCharacters) {
        @Override
        public String toString() {
            return "EvidenceRequest[redacted]";
        }
    }

    private static final class WorkloadUnauthorized extends RuntimeException {}
}
