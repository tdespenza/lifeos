# Trust Ledger service API

Gateway base URL: `http://localhost:8080`. The authenticated `/api/v1/trust` route forwards these endpoints.

Service URL for local direct development: `http://localhost:8087`

Management URL (loopback by default): `http://localhost:9087`

The current Trust Ledger service delivers the bounded proof core for FR63 and FR64:
canonical document hashing, deterministic Merkle-proof construction, and local proof verification.
When the opt-in Kafka consumer is enabled, it also durably consumes Document Vault's
`com.lifeos.document.proof.requested.v1` CloudEvent into `lifeos_trust_ledger`, deduplicated by
the request/event UUID and recorded as `PENDING_EXTERNAL_ANCHOR`. An additional opt-in consumer
accepts AI Assistant's hash-only `com.lifeos.ai.audit.hash.requested.v1` CloudEvent and records
`PENDING_EXTERNAL_ANCHOR` in a separate table, with event-id deduplication and conflict rejection.
The service also accepts durable Merkle-root anchor requests for FR65. The asynchronous worker
anchors only a root and reports confirmation after checking the canonical Besu receipt.

## Authentication and authorization

Every endpoint requires `Authorization: Bearer <access-token>`. The service validates the bearer
through identity-service with the `trust-ledger-service` workload credential, then requests the
exact V2 personal-tenant collection capability for the operation. The resource facts are entirely
service-derived: resource type `trust-ledger`, validated account tenant, and an empty attribute
map. Document content, document identifiers, and caller-supplied ownership facts never enter the
authorization decision.

| Endpoint | Identity V2 action |
| --- | --- |
| `POST /api/v1/trust/document-proofs` | `trust:document-proof-create` |
| `POST /api/v1/trust/merkle-proofs` | `trust:merkle-proof-create` |
| `POST /api/v1/trust/merkle-proofs/verify` | `trust:proof-verify` |
| `POST /api/v1/trust/merkle-root-anchors` | `trust:anchor-create` |
| `GET /api/v1/trust/merkle-root-anchors/{trackingId}` | `trust:credential-verify` |
| `POST /api/v1/trust/document-proof-requests/{requestId}/anchor` | `trust:anchor-create` |
| `GET /api/v1/trust/document-proof-requests/{requestId}/anchor` | `trust:credential-verify` |
| `POST /api/v1/trust/document-proof-requests/{requestId}/verify` | `trust:credential-verify` |
| `POST /api/v1/trust/goal-certificates` | `trust:goal-certificate-create` |
| `GET /api/v1/trust/goal-certificates/{certificateId}` | `trust:credential-verify` |
| `POST /api/v1/trust/goal-certificates/{certificateId}/verify` | `trust:credential-verify` |

Media uses one internal workload-authenticated command for digest-only session-summary proofs:
`POST /api/v1/internal/trust/session-summary-anchors`. It accepts the Media workload identity,
Idempotency-Key, validated subject proof, artifact UUID/version, and a 64-character SHA-256 digest;
it never accepts transcript or summary content. The exact V2 capability is
`trust:session-summary-anchor`. A matching durable retry replays its result, while an external
anchor failure returns a retryable unavailable response and leaves the request reconcilable by key.

The public proof operations are pure computation: they do not create a public server-side record,
so the same valid retry recomputes the same result without an `Idempotency-Key`. The Kafka consumers
are deliberately separate from that API and use immutable CloudEvent UUIDs as durable inbox keys.
They are disabled by default; enabling them requires the Trust Ledger database and the versioned
topics plus `.DLT`. Malformed records receive two one-second retries and then go to the `.DLT` topic.
AI commitments use a distinct topic/group from document proofs.
Anchor and certificate mutations require a durable idempotency key and use a short database claim
before the external call. Submit the Merkle root explicitly after generating the proof.

### Merkle-root anchors

Send `POST /api/v1/trust/merkle-root-anchors` with the bearer credential, an `Idempotency-Key`
of 1–128 ASCII characters from `A–Z a–z 0–9 . _ ~ -`, and one JSON string field `root`.
Use the nonzero, lowercase 64-hex `root` from `POST /api/v1/trust/merkle-proofs` with no
`0x` prefix. Additional fields return `400`.

The response is `202 Accepted` with a `trackingId`, `state`, and a relative `Location`
of `/api/v1/trust/merkle-root-anchors/{trackingId}`. A matching owner, tenant, key and root
returns the current state and the same ID. Reusing the key for another root returns
`409 IDEMPOTENCY_KEY_CONFLICT`.

If the POST returns `503 ANCHOR_UNAVAILABLE` without a tracking ID, wait for the delay in
`Retry-After` and resubmit the unchanged root with the original `Idempotency-Key`. Use the
tracking ID and Location from the successful response.

Poll the Location with the same bearer owner credentials. An unknown or cross-owner ID returns
the same empty `404` response. A prepared broadcast exposes its transaction hash. Confirmed
status includes `chainId`, `blockNumber`, `blockHash`, and the applied `confirmationDepth`.

| State | Meaning |
| --- | --- |
| `PENDING` | The request is durable and awaiting a signer, worker or initial RPC access. |
| `SUBMITTED` | A signed transaction may have been broadcast or is awaiting receipt/depth. |
| `CONFIRMED` | The expected call succeeded in a canonical block with sufficient depth and verified registry evidence. |
| `FAILED` | Definitive rejection, canonical revert, or pre-submission failure after bounded retry. |
| `INDETERMINATE` | Chain evidence is missing or inconsistent, or the retry budget or confirmation window expired. |

Keep polling the original `Location` with backoff while the state is `PENDING`, `SUBMITTED`,
or `INDETERMINATE`, up to your application's wait limit. An `INDETERMINATE` request can still
confirm while the worker reconciles it. If your wait limit expires, give the original tracking
ID to the operator so they can check whether another attempt is due or recovery is required.
The worker allows one hour to reach confirmation depth after it first observes a canonical receipt.

For `FAILED`, stop automated polling and ask the operator to check the recorded failure and
signer reservation. If you retry the HTTP POST, use the original root and idempotency key to
recover its tracking ID and current state. A fresh key creates a separate request, even for the
same root.

Keep the Merkle root with the proof. With authorized Besu RPC access, use the configured chain
and `AnchorRegistry` contract address to call `isAnchored(bytes32)` with that root through
`eth_call` at a canonical block. If it returns true, call `anchoredAt(bytes32)` at the same
block to read the first anchor timestamp as Unix seconds. When another request anchors an
existing root, its confirmed receipt can refer to a later block. The registry keeps the
timestamp of the first successful anchor.

See the [blockchain runbook](../operations/local-blockchain.md) for opt-in configuration and recovery.

### `POST /api/v1/trust/document-proof-requests/{requestId}/anchor`

Requires `Idempotency-Key` and the `trust:anchor-create` Identity V2 capability. The request UUID
is the durable proof projection key; the idempotency hash is persisted with that row, and a
different key returns `409 IDEMPOTENCY_KEY_CONFLICT`. Concurrent callers are serialized through a
short database claim (`SUBMITTING`), while the external RPC call runs outside the transaction.
Successful receipt confirmation returns `CONFIRMED` with transaction hash and block number.
Disabled, unavailable, or failed Besu calls reset the row to `PENDING_EXTERNAL_ANCHOR` and return
retryable `503 ANCHOR_UNAVAILABLE`; no private document data or owner identifiers are ABI-encoded.

### `GET /api/v1/trust/document-proof-requests/{requestId}/anchor`

Requires the `trust:credential-verify` capability. It returns only the caller's durable request
state, transaction hash, block number, and update timestamp. Missing and cross-owner request IDs
return the same retryable unavailable response; the endpoint never discloses another account's
document or checksum.

### `POST /api/v1/trust/document-proof-requests/{requestId}/verify`

The caller supplies the expected document UUID, immutable version, and SHA-256 checksum. The
service compares those facts with the owner-scoped durable projection and returns `VALID` only
after a confirmed external receipt. A matching pending projection is
`INDETERMINATE_EXTERNAL_ANCHOR`; a mismatch is `INVALID`.

### `POST /api/v1/trust/goal-certificates`

Requires `trust:goal-certificate-create` and a durable `Idempotency-Key`. The request contains only
a goal UUID. Trust Ledger calls Task/Goal's workload-authenticated internal projection, which
rechecks the caller's Identity proof, owner/tenant scope, and `COMPLETED` lifecycle state before
returning the immutable goal version and completion timestamp. The certificate digest is
`SHA-256("lifeos-goal-certificate-v1\\n" + goalId + "\\n" + goalVersion + "\\n" + completedAt)`;
title, notes, task links, and other private goal data are excluded. The durable response is
`PENDING_EXTERNAL_ANCHOR` when Besu is disabled (or briefly `SUBMITTING` during one bounded anchor
attempt) and becomes `CONFIRMED` only after a chain receipt.
Matching retries replay the same certificate; a key reused for another goal returns `409`.

### `GET /api/v1/trust/goal-certificates/{certificateId}`

Requires `trust:credential-verify` and returns only the caller's certificate id, goal UUID,
immutable version/time, derived digest, and optional transaction receipt. Missing and cross-owner
IDs return a generic unavailable response.

### `POST /api/v1/trust/goal-certificates/{certificateId}/verify`

The caller supplies the goal UUID, immutable version, completion timestamp, and 64-character
certificate digest. Trust Ledger recomputes the domain-separated digest and compares the
owner-scoped durable record. It returns `VALID` only when the facts match and a receipt-confirmed
anchor exists; a matching pending or submitting certificate is `INDETERMINATE_EXTERNAL_ANCHOR`,
never valid by fallback. A mismatched or tampered presentation returns `INVALID`.

| Status | Code | Meaning |
| --- | --- | --- |
| `400` | `INVALID_PROOF_INPUT` | Invalid metadata, digest, ordering, duplicate leaf, proof path, or bounded input |
| `401` | `AUTHENTICATION_REQUIRED` | Missing or invalid bearer credential |
| `403` | `AUTHORIZATION_DENIED` | Identity denied the exact Trust Ledger action |
| `413` | `DOCUMENT_TOO_LARGE` | Multipart input exceeded the configured maximum |
| `422` | `DOCUMENT_UNREADABLE` | The upload stream could not be read safely |
| `503` | `AUTHORIZATION_UNAVAILABLE` | Identity validation or a current policy decision is unavailable; retry shortly |

Responses and logs omit upload content, filenames, token values, document identifiers, and private
metadata. Every request gets a validated or generated `X-Correlation-ID`; Prometheus exposes
`lifeos.trust.proof.operation` timers with only `operation` and `outcome` labels.

## `POST /api/v1/trust/document-proofs`

Consumes `multipart/form-data` with:

- `content`: a non-empty document stream, bounded to 100 MiB by default;
- `mediaType`: a safe media-type token such as `application/pdf`;
- `proofPurpose`: a safe semantic token such as `integrity`.

The service streams content through standard SHA-256 in a fixed 16 KiB buffer. The digest input is
domain-separated and binds the canonical lower-case metadata, but excludes names, account IDs,
paths, tags, source URLs, and arbitrary document metadata. It therefore uses O(B) time and O(1)
content memory for B upload bytes.

```json
{
  "algorithm": "SHA-256",
  "digest": "b4f4...64-lowercase-hex-characters...",
  "contentBytes": 1048576
}
```

## `POST /api/v1/trust/merkle-proofs`

Consumes an ordered, unique batch of 1–10,000 SHA-256 document digests. The documented format
uses `SHA-256(0x00 || documentDigest)` for leaves, `SHA-256(0x01 || left || right)` for internal
nodes, and duplicates an odd node as its own right sibling. Input order is intentionally part of
the proof contract.

```json
{
  "documentDigests": [
    "1111111111111111111111111111111111111111111111111111111111111111",
    "2222222222222222222222222222222222222222222222222222222222222222"
  ]
}
```

The response has algorithm `SHA-256-MERKLE-v1`, the root, and one ordered sibling path per input
digest. Building takes O(N) tree storage and O(N) hashing for N leaves; each returned path is
O(log N).

## `POST /api/v1/trust/merkle-proofs/verify`

Consumes a root, original digest, original zero-based leaf index, and at most 32 sibling steps.
Verification reconstructs the root in O(P) time and O(1) additional memory for P proof steps. A
well-formed but altered root, leaf, side, or sibling returns `{ "valid": false }`; malformed or
over-bound input is rejected as `400`, never interpreted as a valid proof.

```json
{
  "valid": true
}
```

## Deployment controls

Required secret: `IDENTITY_TRUST_LEDGER_WORKLOAD_TOKEN`, which must match identity-service's
registered `trust-ledger-service` workload credential. Non-loopback Identity endpoints must use
HTTPS. Relevant resource controls are `TRUST_LEDGER_MAX_DOCUMENT_BYTES`,
`TRUST_LEDGER_MAX_MERKLE_LEAVES`, `TRUST_LEDGER_INBOUND_REQUEST_TIMEOUT`, and the identity
connect/read/concurrency bounds. The Tomcat listener applies the inbound timeout to initial,
keep-alive, and request-body upload reads, while the hashing implementation independently enforces
the configured byte limit. Besu enabling additionally requires `TRUST_LEDGER_BESU_PRIVATE_KEY`,
`TRUST_LEDGER_BESU_CONTRACT_ADDRESS`, and `TRUST_LEDGER_BESU_RPC_URL`; non-loopback RPC URLs must
use HTTPS. The local HTTP RPC URL is loopback-only development scaffolding and is not a private
network or signing-key management solution.
