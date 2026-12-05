# ADR-033: Bounded Qdrant projection and owner-filtered document grounding

## Status

Accepted as an opt-in foundation; production provider and embedding approval remain required.

## Context

FR41 and FR54 need document-grounded answers without copying document bytes into the assistant
database or using an unbounded PostgreSQL scan. The repository already extracts a bounded searchable
text projection in Document Vault, while the AI service deliberately does not retain prompts or
outputs. Qdrant is the dedicated vector boundary selected by ADR-011, but no deployment or model
credentials can be assumed in source control.

## Decision

Document Vault projects bounded extracted chunks after the upload or metadata command commits.
By default it indexes at most 64 chunks of 1,600 characters per document. Each point has
owner/tenant scope, document/chunk UUIDs, a numeric row version, and a bounded snippet for the
summary consumer. A matching idempotent upload or metadata retry rereads the current scoped row and
tries to refresh its projection. Upload reuses the staged text bound to its verified digest.
Metadata refresh extracts from the stored object. A failed refresh leaves the committed change intact. Old points
can still take up places in the top-k results until a collection is rebuilt. Durable reconciliation
and stale-point cleanup remain operational work.

For grounded questions, AI Assistant checks Profile `DOCUMENTS` consent, then uses the authenticated
account and its derived personal tenant to filter Qdrant. Only candidate coordinates travel to Vault.
The assistant calls `DocumentRetrievalService.ResolveCandidates` with mTLS, a deployment-owned
workload token, and the original end-user bearer in transport metadata. Request metadata carries
correlation only. Vault revalidates the bearer through Identity, loads candidates in an owner/tenant
scope, and applies Identity's `document:read` policy. It verifies the length and digest of the
private object before using the same text extraction and chunking logic used by the projection.
Unknown chunks, stale versions, missing rows, and denied documents produce no excerpt.

Vault rechecks policy on contributing documents and performs a final fresh owner/tenant/version
lookup before it builds the response. That is the evidence release check. The policy decision and
relational lookup have separate authorities, so an authorization change after its final decision
can race with release. A later revocation cannot recall excerpts already released. The current row
model has no deletion, ACL, or retention fields. Any future lifecycle operation must commit its
eligibility change at the authority before reporting success, even if physical cleanup lags.

The assistant labels each excerpt with its source document ID and uses a Unicode-normalized term
check: each returned excerpt contains every substantive query term. It discloses that the excerpts
may be insufficient for the full question and leaves `evidenceSufficient=false`. The path uses no
generation provider or confidence score. The deterministic hash embedding can miss relevant
documents, and terms alone cannot establish that the excerpts resolve a question. Missing evidence
returns a content-limited `200`. Unavailable vector search, Identity, Vault, or source storage
returns the same content-free retryable `503`.

The bounded batch uses up to 32 candidate coordinates, two scoped batch reads, two policy decisions
per contributing document at most, and one extraction per eligible document. Vault caps each
source at 50 MiB, a batch at 64 MiB of source bytes and 16,384 UTF-16 code units of response text,
and admits at most eight simultaneous evidence batches. The evidence RPC has a five-second
deadline, with local copy loops checking the remaining budget. An in-process parser may finish
after cancellation; its storage admission slot stays occupied until it exits, and the response
deadline still prevents late evidence release. Work is linear in bounded candidate count, scanned
bytes and extracted text, excluding the dependency calls and parser internals. Full-object
checksum verification adds I/O. Text reads retain only the search prefix in memory, and other formats
are parsed from a verified private staging snapshot. Production storage adapters must implement
the same checksum, size, extraction and deadline contract before enabling this path.

Document summaries additionally require active Profile AI personalization consent with the
`DOCUMENTS` context category. Retrieval is pinned to the highest indexed version for the requested
document, rejects invalid negative versions, and returns the bounded chunk UUIDs used by the
provider. A local deterministic provider may produce an extractive, clearly labeled summary when
explicitly enabled; provider-backed generation and production embedding quality remain deployment
responsibilities.

## Consequences

This creates an independently observable, eventually consistent vector projection and an extractive RAG
contract that can be exercised with local dependencies and provisioned internal credentials. It does not claim durable outbox
reconciliation, model quality, managed consent UX, MongoDB conversation memory, or a hosted provider;
those remain explicit follow-up work before marking FR41/FR54 complete.
