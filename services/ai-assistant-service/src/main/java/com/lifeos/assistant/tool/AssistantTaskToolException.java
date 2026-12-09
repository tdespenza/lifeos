package com.lifeos.assistant.tool;

import com.lifeos.assistant.audit.AssistantAuditRecord.ToolState;

/** The adapter's knowledge of a failed mutation, shared by the audit and REST response. */
public final class AssistantTaskToolException extends RuntimeException {

    private final ToolState disposition;

    private AssistantTaskToolException(ToolState disposition, Throwable cause) {
        super("Task/Goal tool request failed", cause);
        this.disposition = disposition;
    }

    public static AssistantTaskToolException notDispatched(Throwable cause) {
        return new AssistantTaskToolException(ToolState.NOT_DISPATCHED, cause);
    }

    public static AssistantTaskToolException rejected() {
        return new AssistantTaskToolException(ToolState.REJECTED, null);
    }

    public static AssistantTaskToolException idempotencyConflict() {
        return new AssistantTaskToolException(ToolState.IDEMPOTENCY_CONFLICT, null);
    }

    public static AssistantTaskToolException denied() {
        return new AssistantTaskToolException(ToolState.DENIED, null);
    }

    public static AssistantTaskToolException indeterminate(Throwable cause) {
        return new AssistantTaskToolException(ToolState.INDETERMINATE, cause);
    }

    public ToolState disposition() {
        return disposition;
    }
}
