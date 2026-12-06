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
Metadata refresh extracts from the stored object. After the upsert, Vault reads the current
scoped row version and removes older points for that document, owner, and tenant. This also
cleans up a late writer's own points if the row advanced. The write and prune use Qdrant's
strong ordering and wait for completion. A failed projection leaves the committed change intact
and can leave stale points until a matching retry completes. Durable reconciliation remains
operational work. [Qdrant 1.14 point deletion](https://api.qdrant.tech/v-1-14-x/api-reference/points/delete-points).

For grounded questions, AI Assistant checks Profile `DOCUMENTS` consent, then uses the authenticated
account and its derived personal tenant to filter Qdrant. Only candidate coordinates travel to Vault.
The assistant calls `DocumentRetrievalService.ResolveCandidates` with mTLS, a deployment-owned
workload token, and the original end-user bearer in transport metadata. Request metadata carries
correlation only. Vault revalidates the bearer through Identity, loads candidates in an owner/tenant
scope, and applies Identity's `document:read` policy. It verifies the length and digest of the
private object before using the same text extraction and chunking logic used by the projection.
Vault can extend a requested chunk to sentence boundaries within the 4,096 UTF-16-code-unit limit.
If the reconstructed sentences exceed the limit, Vault keeps complete sentences inside the chunk.
A leading date reference or correction can include its preceding sentence within the same limit.
Vault admits complete windows within an equal share of the envelope first, then uses spare
capacity for larger windows in retrieval rank order. It emits the selected windows in the
original order. The extractor reports a cutoff separately from source completion. Vault discards the last sentence of a truncated projection because its full scope
cannot be verified. Unknown chunks, stale versions, missing rows, and denied documents produce no
excerpt.

Vault rechecks policy on contributing documents and performs a final fresh owner/tenant/version
lookup before it builds the response. That is the evidence release check. The policy decision and
relational lookup have separate authorities, so an authorization change after its final decision
can race with release. A later revocation cannot recall excerpts already released. The current row
model has no deletion, ACL, or retention fields. Any future lifecycle operation must commit its
eligibility change at the authority before reporting success, even if physical cleanup lags.

The assistant labels each excerpt with its source document ID. A bounded English matcher checks
for an explicit value attached to the question's normalized topics. It recognizes direct dates,
locations, amounts with units, and labeled fields. A date in the next sentence can qualify when
that sentence refers to the topic statement. Complete supporting assertions are the unit of both
matching and response budgeting. Quotes keep scope, comparisons and alternatives. Pointers to
another source do not supply the requested value. Linked date values are compared by the scope
they are assigned to. A separate event date in the same sentence does not enter that comparison.
An explicit correction can supersede a preceding assertion for the same event and scope in one
verified window and takes precedence over a corroborating quote with the same assignments.
When applicable dates differ, the assistant reports the uncertainty and uses the shortest
complete citation for each assignment among equally preferred assertions. If they cannot fit
together, the response uses the budget error. Identical passages from the same document count once. The request-wide budget includes
every source label and the limitation notice. The matcher and deterministic hash embedding can
miss relevant evidence.
The assistant leaves `evidenceSufficient=false`. Missing evidence returns an insufficient-evidence
`200`. Verified passages that cannot fit with their attribution and limitation notice produce a
budget-specific `422`. Unavailable vector search, Identity, Vault, or source storage returns the
same content-free retryable `503`.

The bounded batch uses up to 32 candidate coordinates, two scoped batch reads, two policy decisions
per contributing document at most, and one extraction per eligible document. Vault caps each
source at 50 MiB, a batch at 64 MiB of source bytes and 16,384 UTF-16 code units of response text,
and admits at most eight simultaneous evidence batches. Vault reads in retrieval rank order and
skips sources whose byte size exceeds the remaining budget. If an attempted object read fails,
Vault discards all excerpts from that batch. The evidence RPC has a five-second deadline. Local
copy loops check the remaining budget. An in-process parser may finish after cancellation. Its
storage admission slot stays occupied until it exits, and the deadline prevents late release. Object scanning is linear in the bounded bytes and
extracted text. Envelope allocation sorts at most 32 candidates by whether they fit their share. Full-object
checksum verification adds I/O. Text reads retain only the search prefix in memory, and other formats
are parsed from a verified private staging snapshot. PDF extraction retains the first 65,536
normalized characters across up to 100 pages. Production storage adapters must implement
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
