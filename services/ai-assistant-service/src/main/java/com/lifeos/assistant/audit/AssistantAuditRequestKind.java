package com.lifeos.assistant.audit;

/** Bounded classifications for audited assistant API decisions. */
public enum AssistantAuditRequestKind {
    AUTHENTICATION,
    REQUEST_VALIDATION,
    CONVERSATION_CREATE,
    CONVERSATION_READ,
    CONVERSATION_RETENTION,
    GENERATION_REQUEST,
    TOOL_EXECUTION
}
