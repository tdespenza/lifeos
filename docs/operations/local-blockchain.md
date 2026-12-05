# Local blockchain and root anchoring

The `blockchain` Compose profile runs the pinned Hyperledger Besu image with a single-validator
QBFT genesis, chain ID `1337`, and loopback-only JSON-RPC. Besu generates the validator key and
genesis on the first start. The `besu-qbft-data` volume keeps the generated network and its ledger. Any old `besu-data` volume belongs to
the previous development chain. One validator provides no independent or production-grade finality.

Use the local Compose environment documented in [CONTRIBUTING.md](../../CONTRIBUTING.md).

```bash
docker compose --env-file infrastructure/docker-compose/.env \
  -f infrastructure/docker-compose/docker-compose.yml --profile blockchain up -d besu
```

Check that `eth_blockNumber` advances at `http://127.0.0.1:8545` before deploying. Compile
`contracts/trust-ledger/src/main/solidity/AnchorRegistry.sol` for the London EVM and deploy it
from a funded deployment account. The genesis funds the local fixture accounts derived from the
hex scalars `2` (deployment) and `3` (the dedicated root signer). These prefunded accounts are
public test fixtures. For a full disposable exercise, run:

```bash
bash scripts/test-local-root-anchor.sh
```

The exercise uses JDK 25, Docker, Node.js and npm. It starts disposable Postgres, Kafka, Besu and
gateway dependencies with no published ports. It compiles and deploys the actual Solidity
registry, runs the gateway request and polling flow with synthetic Identity responses, injects
losses before and after broadcast, and checks the transaction bytes, receipt depth, duplicate-root
behavior, and Kafka redelivery.

## Worker configuration

| Setting | Value |
| --- | --- |
| `TRUST_LEDGER_ROOT_ANCHOR_ENABLED` | Defaults to `false`. Authenticated requests are still accepted as `PENDING`. |
| `TRUST_LEDGER_ROOT_ANCHOR_SIGNER_PRIVATE_KEY` | Dedicated 64-hex signer key supplied via the deployment secret source. |
| `TRUST_LEDGER_ROOT_ANCHOR_CONFIRMATION_DEPTH` | Defaults to `1` inclusion. Allowed range is 1–128. The chosen depth is stored when the transaction is signed. |
| `TRUST_LEDGER_BESU_CONTRACT_ADDRESS` | Address of the deployed and reviewed `AnchorRegistry` on the configured chain. |
| `TRUST_LEDGER_BESU_CHAIN_ID`, `TRUST_LEDGER_BESU_RPC_URL` | The intended chain and RPC endpoint. Non-loopback RPC requires HTTPS. |
| `TRUST_LEDGER_BESU_REQUEST_TIMEOUT`, `TRUST_LEDGER_BESU_GAS_LIMIT`, `TRUST_LEDGER_BESU_GAS_PRICE_WEI` | Bounded RPC timeout and transaction settings shared with the existing adapter. |
| `LIFEOS_KAFKA_BOOTSTRAP_SERVERS` | Kafka endpoints. Provision `lifeos.trust.merkle-root-anchor.requested.v1` and its `.DLT` with service-only ACLs. |

Replicas share the Trust Ledger PostgreSQL database and the same root signer. No wallet,
manual operator, deployment tool, or synchronous service may send through that account. The
older synchronous adapter uses `TRUST_LEDGER_BESU_ENABLED` and `TRUST_LEDGER_BESU_PRIVATE_KEY`
independently. Drain the existing account through confirmation before changing the chain,
signer, or contract. Store unresolved signed bytes and database backups with write/read access
restricted to the Trust Ledger database role and authorized recovery personnel. Disable SQL
parameter logging and exclude signed payloads from diagnostics.

## Recovery

- Use `trust.root.anchor.state`, `trust.root.anchor.exhausted`, `trust.root.anchor.outbox.age`,
  `trust.root.anchor.rpc.failures`, and `trust.root.anchor.confirmation` to distinguish provider
  failures, relay backlog and confirmation delay. Use W3C trace IDs to follow API, relay, consumer
  and RPC spans. Inspect classification codes in the request table through restricted access.
- The outbox takes up to eight publication attempts with jitter. Published rows are removed
  after seven days. Rows with `dead_at` remain for incident review. After fixing broker access,
  the operator can clear the dead marker, lease fields and attempt counter on that same row and
  set its due time to now. Its immutable event UUID survives replay. Malformed inputs can also
  reach Kafka's `.DLT`. The scanner recovers due requests even when Kafka is unavailable.
- The chain worker has a twenty-attempt budget for failed or ambiguous work, including expired
  leases. Healthy canonical receipts below the configured depth are checked every five seconds
  within one hour of the first recorded canonical observation. This accommodates 128 confirmations
  on a ten-second chain. If the window or retry budget expires, the request stops polling and the
  signer stays reserved while its nonce is unresolved. Inspect `root_due_at` and `last_failure_code`
  by the caller's tracking ID to distinguish scheduled work from operator recovery.
- Before resuming, compare the stored hash, chain, contract, sender nonce, and observed block
  against the reviewed node. Inspect `eth_getTransactionByHash`, `eth_getTransactionReceipt`,
  canonical block hashes, and latest and pending nonces. To requeue a recoverable exhausted
  request, check that its lease is inactive and any signed transaction still holds the signer
  reservation. Reset `root_attempts` and set `root_due_at` to now. If a canonical receipt was
  previously recorded, refresh `receipt_observed_at` to open another confirmation window.
  Preserve its transaction identity, receipt evidence, and signed bytes.
- A definitive first-send validation rejection makes the request `FAILED`. When the expected
  chain reports the same reserved nonce in both latest and pending state, the worker releases
  that nonce for another request and scrubs the rejected bytes. If those facts cannot be verified,
  the signer stays reserved for investigation. An exhausted or requeued request keeps its
  original transaction hash. Do not reset a signed request to `PENDING` or replace its signature
  to advance the queue. Canonical inclusion at the configured depth also releases the signer
  and scrubs the signed bytes. For a fee-cap rejection, compare the worker's gas price with
  the Besu RPC transaction fee cap before resuming traffic.

Production operation requires private multi-validator infrastructure, authenticated TLS RPC,
controlled contract deployment, managed signer custody, backups and staging evidence.
