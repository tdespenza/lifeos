# Grounded document retrieval

Grounded questions use `POST /api/v1/assistant/grounded-questions` with an authorized end-user
bearer and active Profile `DOCUMENTS` consent. Both ends of the internal evidence RPC are opt-in.

## Configuration

- Set `DOCUMENT_VAULT_QDRANT_ENABLED=true` on Vault and `QDRANT_ENABLED=true` on Assistant.
  Configure the same Qdrant collection and vector size. Fix the Vault extraction and chunk settings
  for a collection. When those settings change, rebuild the projection from the stored objects.
- Set `DOCUMENT_VAULT_EVIDENCE_GRPC_ENABLED=true` and
  `AI_ASSISTANT_DOCUMENT_EVIDENCE_GRPC_ENABLED=true`. Each prefix accepts `_PORT` (default
  10087), `_CERTIFICATE_CHAIN`, `_PRIVATE_KEY`, `_TRUST_CERTIFICATE_COLLECTION`, and
  `_WORKLOAD_TOKEN`. Configure `AI_ASSISTANT_DOCUMENT_EVIDENCE_GRPC_HOST` to match the Vault
  certificate. Mount deployment-owned PEM files, use a dedicated workload token shared with Vault,
  and keep the port on the private service network. The gateway continues to use the assistant's
  public HTTP route.
- Provide the Vault Identity workload with its existing authentication and `document:read`
  capabilities. A production storage adapter must implement verified, bounded private reads.

## Diagnosis and recovery

The Prometheus endpoint exposes these latency timers with an `outcome` tag. Vault Identity
also has a bounded `operation` tag for authentication and authorization.

| Service | Timer | Meaning |
| --- | --- | --- |
| Assistant | `lifeos.assistant.grounding.vector` | Qdrant search and candidate validation |
| Assistant | `lifeos.assistant.grounding.vault` | Evidence RPC and envelope validation |
| Vault | `lifeos.document_vault.evidence` | Evidence admission and end-to-end resolution |
| Vault | `lifeos.document_vault.evidence.identity` | Identity authentication and read decisions |
| Vault | `lifeos.document_vault.source_storage` | Verified object access and extraction |

Micrometer emits Prometheus timer series with the `_seconds` suffix. Trace context travels in gRPC
metadata. The correlation ID travels in `RequestMetadata` and follows the Vault Identity requests.
The timers and spans use fixed names and low-cardinality outcomes. Avoid capturing RPC messages or
transport credentials in diagnostic logging.

A valid request with no matching current source returns a `200` with insufficient evidence.
`422 GROUNDED_ANSWER_BUDGET_TOO_SMALL` means a relevant passage and its attribution could not
fit. Increase `maxOutputTokens` or omit it for the default. Vault may skip healthy lower-ranked
sources that cannot fit within its 64 MiB read budget. A dependency failure returns a content-free,
retryable `503 GROUNDED_ANSWER_UNAVAILABLE`. Compare
the Assistant and Vault timers to locate the failed hop. After an index outage, retry the original
upload or metadata command with the same idempotency key and payload. Upload retries reuse their
verified upload bytes. Metadata retries reread the stored object. Both refresh the current row's
projection, prune superseded points for that document, and replay the original command response.
A failed write or prune can leave stale points in the search window until retry. If affected
documents cannot be repaired by replay, rebuild the collection from authorized current source
rows and switch the configured collection together on both services. Rebuilds use external tooling.

## Local bounded benchmark

Run the opt-in integration benchmark with Java 25:

```bash
LIFEOS_GROUNDING_BENCHMARK=1 ./gradlew --rerun-tasks :services:document-vault-service:test \
  --tests '*GroundedDocumentAnswerIntegrationTest.boundedBatchBenchmark'
```

The fixture projects one 64,972-byte text object containing repeated budget statements through
the Vault upload path, returns 32 chunk coordinates from a controlled Qdrant response, and verifies
the source ID in the assistant HTTP response. It uses H2, the local object store, in-process gRPC,
and controlled Identity/Qdrant adapters. There are 10 warmup requests and 30 measured requests.
The Gradle JUnit XML captures candidate count, source bytes, p50 and p95. A JDK 25 macOS arm64
run on 2026-12-05 measured 11.66 ms p50 and 20.92 ms p95 across the 30 samples. This includes
checking the bounded verified passages for competing assertions before assembling the answer.
Network, production storage, TLS handshake, and real Qdrant search latency require a deployed fixture.
