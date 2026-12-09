# ADR-044: Deterministic commitments for redacted AI audit events

## Status

Accepted — foundation and opt-in relay implemented; external anchoring remains pending.

## Context

The AI Assistant already persists bounded audit metadata and keyed fingerprints, but an audit row
did not yet have a stable commitment that could be handed to an outbox or Trust Ledger without
reconstructing private request content. FR59 requires durable auditability and FR67 requires an
eventual hash-only blockchain boundary.

## Decision

Each new `assistant_request_audit_event` stores a lowercase SHA-256 commitment over its
canonical persisted fields. The sequence uses the V3 field order with `commitment_version` as its
first field in version 2, followed by the original sequence and then the returned context IDs,
tool confirmation ID, and tool result ID. For each field, encode null as `-1:` or prefix its text with the Java
string length and a colon. Hash the UTF-8 bytes of the concatenated sequence. Confidence uses
four decimal places in version 2. IDs, outcomes, context pairs and safety flags are canonical
before writing. Raw request and response bodies and client addresses contribute only their
keyed fingerprints where applicable. The database row ID and timestamp sit outside the sequence.
The audit boundary uses reviewed provider and model labels or a keyed reference to the actual
selection. That choice also protects an opaque credential accidentally assigned to a model setting.

A null version with an existing hash identifies version 1. Its sequence starts with the conversation
ID and retains the original redacted fields and legacy strings as written.
Legacy confidence used the original decimal scale. To verify a row read from a fixed-scale
numeric column, try the exact representations at scales zero through four without rounding.
Rows without a historical hash keep both fields null. Migration leaves the historical hashes
and existing outbox envelopes intact.

The same transaction writes an `ai_audit_hash_outbox_event` envelope for rows with owner and
conversation IDs. With `AI_ASSISTANT_AUDIT_OUTBOX_RELAY_ENABLED=true`, the bounded leased relay
publishes that hash-only CloudEvent to Kafka with an idempotent producer, capped retries, and
local dead-letter storage. The default deployment keeps the relay disabled.

Decision coverage uses one terminal write with a classified outcome and the metadata of reached
phases. The generation audit commits before publishing encrypted history. A later retention
failure creates a separate correlated fact. Recommendations record considered IDs and the returned
subset, and summaries reference the retained messages that contributed to their transcript. A
confirmed Task/Goal mutation needs a durable attempt first and a committed result before the
assistant can claim completion. The same downstream idempotency key lets the caller retry an
indeterminate attempt. The Task/Goal adapter supplies one failure disposition used by both the
terminal audit and the API response. A downstream key bound to a different request is a
definitive conflict even when the assistant's reservation belongs to a different conversation.
Successful reconciliation records share the original confirmation UUID and identify the returned
Task or Goal. Operators use bounded, owner-checked
correlation and confirmation queries. [Assistant API investigation procedure](../api/ai-assistant-service.md#investigate-a-decision)

## Consequences

- Audit integrity can be checked or exported without retaining private AI content.
- A durable outbox prevents a successful audit write from being silently detached from its future
  anchoring workflow.
- Canonical length-prefixing prevents delimiter ambiguity and preserves null-vs-empty semantics.
- Existing rows are migrated without fabricating historical hashes.
- Kafka ACLs/topic retention and a reviewed Trust Ledger/Besu anchor worker are still required for
  FR67; the relay only provides at-least-once broker delivery.

## Verification

`AssistantResponseAuditIntegrationTest` asserts that a successful response persists a 64-character
commitment and a correlation ID in the outbox envelope and excludes the prompt and completion.
`AssistantAuditCanonicalizationTest` verifies stable context and flag order and decimal scale.
`AssistantControllerContractTest` reads response-linked audit rows and injects transaction failures
before history publication and before and after a tool call.
`AssistantPostgresAuditMigrationTest` applies production Flyway migrations and verifies that
the audit writer persists all eight document/chunk pairs and all eight returned recommendation IDs.
Relay configuration is opt-in and bounded by lease, retry, batch, concurrency, and publish-timeout properties under
`ai-assistant.audit-outbox`.
