package com.lifeos.trustledger.api;

import com.lifeos.trustledger.access.TrustAccessService;
import com.lifeos.trustledger.access.TrustAuthorizationResource;
import com.lifeos.trustledger.access.TrustSubject;
import com.lifeos.trustledger.anchor.TrustAnchorUnavailableException;
import com.lifeos.trustledger.anchor.TrustDigestAnchorService;
import com.lifeos.trustledger.anchor.TrustRootAnchorStatus;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
class TrustRootAnchorController {

    static final String PATH = "/api/v1/trust/merkle-root-anchors";
    static final String STATUS_PATH = PATH + "/{trackingId}";
    private final TrustAccessService access;
    private final TrustDigestAnchorService anchors;

    TrustRootAnchorController(TrustAccessService access, TrustDigestAnchorService anchors) {
        this.access = access;
        this.anchors = anchors;
    }

    @PostMapping(value = PATH, consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<TrustRootAnchorStatus> create(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestHeader("Idempotency-Key") String key,
            @RequestBody JsonNode request) {
        TrustSubject subject = authorize(authorization, "trust:anchor-create");
        if (!request.isObject() || request.size() != 1 || !request.path("root").isTextual()) {
            throw new IllegalArgumentException("A root string is required");
        }
        var anchor = anchors.requestRoot(subject, request.path("root").asText(), key);
        return ResponseEntity.accepted().location(URI.create(PATH + "/" + anchor.trackingId())).body(anchor);
    }

    @GetMapping(STATUS_PATH)
    ResponseEntity<TrustRootAnchorStatus> status(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable UUID trackingId) {
        return ResponseEntity.of(anchors.rootStatus(authorize(authorization, "trust:credential-verify"), trackingId));
    }

    @ExceptionHandler(TrustAnchorUnavailableException.class)
    ResponseEntity<ProblemDetail> submissionUnavailable() {
        return TrustLedgerExceptionHandler.anchorUnavailableResponse(
                "The service could not accept the Merkle root anchor submission");
    }

    private TrustSubject authorize(String authorization, String action) {
        TrustSubject subject = access.authenticate(authorization);
        access.authorize(subject, action, TrustAuthorizationResource.forSubject(subject));
        return subject;
    }
}
