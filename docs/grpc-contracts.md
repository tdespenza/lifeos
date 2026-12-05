# Versioned gRPC contracts

`contracts:grpc-contracts` is the single generated-Java source for synchronous internal LifeOS
protocols. Every protobuf package and RPC service name includes `v1`; a breaking change creates a
new versioned package and leaves existing generated classes available until every consumer migrates.

The initial contract set defines narrow read-side shapes for Calendar availability, Finance period
summaries, Task planning projections, authorized Document excerpts, and Analytics dashboard
aggregation. It intentionally does not define a generic `execute` RPC or carry bearer tokens,
workload secrets, tenant claims, or arbitrary JSON. gRPC transport metadata and mTLS/workload
interceptors establish caller identity; `RequestMetadata` carries only the correlation ID needed for
trace continuity.

Task/Goal, Calendar, and Finance now expose opt-in metrics hosts on their internal gRPC ports. Each
requires mTLS with client certificates plus the deployment-owned
`x-lifeos-workload-token` metadata, validates the owner/tenant scope and period bound, and returns
bounded counts with an observation timestamp. Enable each host only with its service-specific
`*_GRPC_ENABLED=true`, `*_GRPC_TLS_ENABLED=true`, certificate/key/trust paths, and
`*_GRPC_WORKLOAD_TOKEN` settings; the default is disabled so local REST development is unchanged.

Document Vault serves `DocumentRetrievalService.ResolveCandidates` on an opt-in internal mTLS
port. The assistant supplies its workload token and the end-user bearer in transport metadata.
The request carries up to 32 document/version/chunk coordinates, with a presence-checked numeric
version. Vault returns a bounded ordered subset after checking the private source and read policy.
See [the grounded retrieval runbook](operations/grounded-document-retrieval.md).

Other generated contracts can be adopted as their service and client implementations are ready.

Generated code is deterministic build output. Run:

```bash
./gradlew :contracts:grpc-contracts:check
```

The descriptor test ensures all emitted service names retain their explicit versioned namespace.
