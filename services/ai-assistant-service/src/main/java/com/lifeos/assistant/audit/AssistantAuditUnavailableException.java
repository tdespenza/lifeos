package com.lifeos.assistant.audit;

/** Fails an assistant decision closed when it cannot be durably audited. */
public class AssistantAuditUnavailableException extends RuntimeException {

    private final boolean toolIndeterminate;

    public AssistantAuditUnavailableException(boolean toolIndeterminate) {
        super("Assistant audit unavailable");
        this.toolIndeterminate = toolIndeterminate;
    }

    public boolean toolIndeterminate() {
        return toolIndeterminate;
    }
}
