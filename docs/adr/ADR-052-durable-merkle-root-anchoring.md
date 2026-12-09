# ADR-052 — Durable Merkle-root anchoring

## Context

FR65 and Story 8.3 require a private-chain timestamp for an authenticated user's Merkle root. The
planning basis is the owner-provided REQUIREMENTS.md, the tracked epic and issue, and ADR-013,
ADR-016, ADR-017, and ADR-018. The epic's referenced architecture diagram was unavailable.

## Decision

Trust Ledger extends its digest request with a Merkle-root kind. The existing unique reservation
scopes a hashed idempotency key to the validated owner, tenant and root kind. The first request
also commits an immutable V1 CloudEvent outbox row in the same PostgreSQL transaction. The event
carries one opaque request UUID. Kafka partitions by request UUID and the consumer records the
event UUID in the request before acknowledgement. A bounded due-work scan recovers requests
independently of broker delivery and the relay retries expired publication leases.

The root worker owns a dedicated funded signer per chain. A locked PostgreSQL signer row reserves
one active request across replicas. The worker releases it when canonical inclusion consumes the
nonce, unsigned work ends, or a definitive first-send rejection is followed by matching latest
and pending nonce checks agree on the reserved nonce on the expected chain. Before calling
`eth_sendRawTransaction` the worker commits the target, nonce, signed bytes, local hash, depth
policy, and a `SUBMITTED` intent. Every
rebroadcast uses those bytes. Calldata is exactly `anchorRoot(bytes32)`; the registry stores the
root and its first block timestamp. A different request can anchor the same root, and the contract
preserves its original timestamp.

Confirmation requires a successful receipt, the expected signed transaction call, a canonical
inclusion block, the persisted confirmation depth, and a matching registry event or the duplicate
root's historical `isAnchored` result. A missing or changed observed inclusion freezes automatic
confirmation until matching canonical evidence returns. Definitive rejection or canonical revert
yields `FAILED`. An ambiguous send, missing evidence, or exhausted reconciliation can yield
`INDETERMINATE`. Healthy shallow receipts use a five-second poll delay and a one-hour window
measured from the first stored canonical observation. Failed or ambiguous checks and expired
worker leases use the separate twenty-attempt budget. Lease tokens fence writes after expiration.
Transaction hashes and receipt evidence survive terminal states. Signed bytes are scrubbed when
the nonce is consumed or known reusable, and retained with restricted access during uncertainty.

The local Besu profile generates an isolated single-validator QBFT genesis on first start. It has
two public prefunded test accounts and provides no independent finality. The worker is opt-in. Media, document proofs,
and goal certificates continue to use their established service contracts.

## Consequences

The database is the source of truth, and Kafka primarily shortens dispatch latency. Indexed scans
claim one row per iteration and release database locks before broker or chain calls. One unresolved
nonce stalls its account, including later requests, until reconciliation. This bounds chain work per
signer and prevents a gap or overlapping transactions from hiding uncertainty. Replicas share
the same dedicated account and PostgreSQL database. Scaling throughput or adding signer rotation
requires a deliberate ownership change.

Observations use fixed operation names, W3C trace context, and bounded state classifications.
Outbox dead letters are durable and operator-visible. Recovery and proof of the local deployment
are described in the [local blockchain runbook](../operations/local-blockchain.md).
