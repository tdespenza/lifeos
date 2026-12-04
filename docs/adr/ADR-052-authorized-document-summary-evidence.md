# ADR-052: Authorized document summary evidence

## Status

Accepted for the bounded local implementation. Production use requires a reviewed object-store
adapter, workload credentials, transport configuration, and an approved generation provider.

## Decision

Document summaries obtain a fresh evidence snapshot from Document Vault, rather than inferring
completeness or the current document version from the eventually consistent Qdrant projection.
An independently authenticated assistant workload supplies the Identity subject proof; Vault
loads the owner-scoped row and makes the normal Identity READ decision using its own resource facts.
The snapshot is issued only if the metadata version is unchanged after reading. It is the
authorization and version point for the request; no lock is held during generation. The version
is the Vault metadata representation version; historical content is not available.

Only complete, nonblank UTF-8 `text/plain`, `text/csv`, and `text/markdown` objects of at most
8,192 bytes are supported. Eight ordered chunks of at most 1,024 UTF-16 characters preserve
surrogate pairs. The assistant also enforces its configured complete-prompt budget. Unsupported,
missing, malformed, altered, oversized, denied, or concurrently modified documents fail closed;
no prefix is summarized. Upload signature and size checks do not constitute malware scanning.
The summary is ephemeral and identifies its document, version, and original evidence chunks.
The complete evidence text is joined in chunk order before safety assessment so a redaction or
instruction cannot evade detection by crossing a chunk boundary. The provider receives the ordered
source IDs and the redacted joined evidence. The complete prompt is also assessed before generation:
recognized PII is redacted, so provider input may differ from the original chunks, and
prompt-injection patterns are rejected. Audit records
contain identifiers and redacted outcomes, never source text or credentials.

## Consequences

The local adapter performs linear work in admitted object bytes and text, with memory bounded by
the 8,192-byte object and eight-chunk envelope. There is no unbounded scan or retry. The production
adapter must implement the bounded, integrity-verified read contract before it can support summaries.
PDF, Office, HTML, image and OCR summaries are not supported. Grounded questions retain their
separate best-effort Qdrant retrieval behavior.

Local object reads and assistant Vault requests have deadlines and separate admission limits.
Cancellation cannot force a stalled filesystem or HTTP implementation to stop; a worker retains
its permit until it exits, limiting retained work rather than admitting unbounded replacements.
