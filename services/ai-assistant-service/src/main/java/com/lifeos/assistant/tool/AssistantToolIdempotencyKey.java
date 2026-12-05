package com.lifeos.assistant.tool;

import java.util.List;
import java.util.regex.Pattern;

/** Strict parser for the assistant tool's durable downstream retry key. */
public final class AssistantToolIdempotencyKey {

    public static final String HEADER_NAME = "Idempotency-Key";

    // Matches TaskIdempotencyKey and GoalIdempotencyKey at the downstream command boundary.
    private static final Pattern MUTATION_KEY = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._~-]{0,127}");
    private static final Pattern PROPOSAL_KEY = Pattern.compile("[!-~]{1,128}");

    private AssistantToolIdempotencyKey() {
    }

    public static String requireSingle(List<String> values, AssistantToolOperation operation) {
        if (values == null || values.size() != 1) {
            throw new IllegalArgumentException("Exactly one Idempotency-Key header is required");
        }
        String value = values.getFirst();
        Pattern format = operation == AssistantToolOperation.DRAFT_FINANCIAL_NOTE ? PROPOSAL_KEY : MUTATION_KEY;
        if (value == null || value.length() > 128 || !format.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid Idempotency-Key header");
        }
        return value;
    }
}
