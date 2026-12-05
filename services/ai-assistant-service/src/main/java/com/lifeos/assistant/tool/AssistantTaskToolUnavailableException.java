package com.lifeos.assistant.tool;

/** Carries whether a failed mutation may already have reached Task/Goal. */
public class AssistantTaskToolUnavailableException extends RuntimeException {

    private final boolean mayHaveDispatched;

    public AssistantTaskToolUnavailableException() {
        this(null);
    }

    public AssistantTaskToolUnavailableException(Throwable cause) {
        this(true, cause);
    }

    private AssistantTaskToolUnavailableException(boolean mayHaveDispatched, Throwable cause) {
        super("The task tool is temporarily unavailable", cause);
        this.mayHaveDispatched = mayHaveDispatched;
    }

    public static AssistantTaskToolUnavailableException notDispatched() {
        return new AssistantTaskToolUnavailableException(false, null);
    }

    public boolean mayHaveDispatched() {
        return mayHaveDispatched;
    }
}
