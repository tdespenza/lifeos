# Why gRPC for internal service-to-service calls?

Worth saying up front: generated gRPC contracts and a narrow live transport slice are implemented,
but the complete service mesh is not. `contracts:grpc-contracts` compiles and tests versioned
Calendar, Finance, Task, Document, and Analytics protobuf/gRPC descriptors. Task/Goal, Calendar,
Finance, and Analytics expose opt-in workload-authenticated mTLS metrics/projection hosts, and the
gateway can use the bounded dashboard hosts for its personal view when deployment certificates and
workload tokens are configured. Current services still use REST for public traffic and a narrow,
workload-authenticated REST adapter for Identity validation and authorization. Document Vault's
opt-in retrieval RPC uses mTLS and a workload token and revalidates the end user through Identity.
Production-wide certificate rollout remains pending.

The reasoning is about what happens as the service count grows across the twelve current modules and future roadmap additions — things like the AI orchestrator calling the algorithm engine per user action, or the task service asking the calendar service to resolve a scheduling conflict. Those are synchronous, request/response calls where the caller genuinely needs an answer before it can proceed, so it's a different problem from the async eventing Kafka/Pulsar will handle.

I considered just reusing REST/JSON internally, since that's already the external API stack and there's zero extra ramp-up. I rejected it as the default for internal calls because the contract is only as good as the OpenAPI spec someone remembered to update — nothing stops the JSON shape from drifting between caller and callee until it breaks at runtime. To be precise about what gRPC actually buys me here: compiling a `.proto` file just validates syntax and generates types for that one build — it doesn't by itself compare an old deployed service's schema against a new one, and protobuf is explicitly designed so most changes (adding a field, for instance) don't break anything at all, since unknown fields are just ignored. What actually gets me safety across independently-deployed services is discipline I still have to enforce: never reusing a field number, using `reserved` on removed fields, versioning packages for real breaking changes, and running a CI compatibility check (e.g. `buf breaking`) that diffs schema versions — not something the compiler catches for free. I also looked at doing everything over Kafka, including request/response, but that just re-invents RPC with a correlation-ID/reply-topic dance and worse latency — the wrong tool for "I need this answer now." Thrift was a real alternative to gRPC technically, but its Spring integration and hiring pool are both smaller, so it didn't earn its keep over gRPC.

The other draw is HTTP/2 plus protobuf's binary encoding on what I expect to be the hottest internal path — AI orchestrator to algorithm engine, invoked repeatedly per user interaction — where JSON's parsing and payload overhead adds up. Native streaming is also a direct fit for algorithm workloads that return partial results incrementally.

The honest tradeoff: gRPC isn't human-readable on the wire, so debugging needs `grpcurl` instead of just reading a network tab, and every contract change needs codegen plus the field-number/versioning discipline above, backed by a CI compatibility check. That's real friction I'm accepting deliberately, scoped to internal-only traffic — REST and GraphQL stay as the external surface, since native gRPC isn't directly usable from a typical browser (gRPC-Web or a gateway-translation layer would be needed for that, which I'm not building since I don't need browser clients calling internal gRPC directly).

Relevant ADRs: [ADR-007](../adr/ADR-007-use-grpc-for-internal-communication.md)
