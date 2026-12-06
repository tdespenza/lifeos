# Observability runbook

## Scope and boundary

The observability Compose profile is a **local-only reference implementation** for the Epic 2
gateway path. It provides an OpenTelemetry Collector, Prometheus, Loki, Tempo, Promtail, Grafana,
a pre-provisioned Epic 2 dashboard, and local alert rules. It gives developers a repeatable way to
inspect a gateway → identity → task-goal request; it is not a deployed production telemetry platform.

The profile does not satisfy a production rollout of NFR13–NFR16 by itself. In particular, it has no
production TLS or mTLS configuration, secret-manager integration, long-term object storage, backup
or disaster-recovery policy, tenant isolation, alert routing/on-call integration, capacity SLO, or
production log-agent deployment. The Promtail Docker-socket integration is intentionally local-only.

## What is collected

| Signal | Local path | Bounded behavior |
| --- | --- | --- |
| Traces | Spring Boot OTLP → Collector → Tempo | Collector memory limiter and bounded exporter queues |
| Metrics | Prometheus scrapes private Actuator endpoints | 15-second scrape interval and seven-day local retention |
| Host-process ECS logs | Service stdout files → Promtail → Loki | The mounted log directory is read-only to Promtail |
| Container ECS logs | Explicitly labelled containers → Promtail → Loki | Promtail rejects containers without the exact opt-in label |

Gateway, identity, and task-goal use ECS structured console logging. Trace IDs remain structured log
fields rather than Loki labels, so a user ID, correlation ID, trace ID, or other unbounded value
cannot create label-cardinality pressure. Grafana’s Loki data source links an ECS trace ID to Tempo.

## Start the local profile

1. Copy [the local Compose template](../../infrastructure/docker-compose/.env.example) to the
   ignored infrastructure/docker-compose/.env file and supply local-only database values. Compose
   interpolates the whole file, so these values are required even when starting only observability.

2. Create a host directory for ECS service output and provide a local Grafana administrator password:

    mkdir -p /tmp/lifeos-observability
   export GRAFANA_ADMIN_PASSWORD="$(openssl rand -base64 32)"

   The base PostgreSQL/Redis Compose path does not require this variable. Grafana is profile-gated
   and fails closed at container startup if the observability profile is selected without a
   non-empty password; this avoids an insecure Grafana default while keeping normal Compose
   validation and data-service startup independent of observability credentials.

3. Start the explicitly named observability services:

    docker compose --env-file infrastructure/docker-compose/.env \
      -f infrastructure/docker-compose/docker-compose.yml \
      --profile observability up -d otel-collector prometheus loki tempo promtail grafana

The profile publishes only loopback ports: Grafana at http://localhost:3000, Prometheus at
http://localhost:9090, Loki at http://localhost:3100, Tempo at http://localhost:3200, and OTLP at
localhost:4317 (gRPC) / localhost:4318 (HTTP). PostgreSQL and Redis are also bound only to
localhost. Never expose these development defaults outside the local machine.

## Connect the currently built services

The default Prometheus targets use host.docker.internal rather than nonexistent service DNS names.
The documented **host-process metrics workflow is supported on Docker Desktop (macOS and Windows)**:
that alias can reach the existing services while their management listeners remain bound to
127.0.0.1. Confirm target health in Prometheus after startup because local firewall or Docker
Desktop settings can still block the connection. The Compose host-gateway mapping supplies the same
alias on native Linux, but a Linux container normally cannot reach a host process bound only to
127.0.0.1 through that bridge address. On native Linux, the telemetry containers, traces, and host
log collection remain usable, but the three host-process Prometheus jobs are intentionally not a
supported path in this reference profile. Use a reviewed loopback-aware proxy restricted to the
Docker bridge, or run the services in a private deployment network, before enabling those jobs; do
not change a management listener to 0.0.0.0 merely to make local scraping work.

For host-run services, retain their safe default management listener addresses and send traces to
the collector:

    export OTEL_EXPORTER_OTLP_TRACES_ENDPOINT=http://localhost:4318/v1/traces
    export LIFEOS_OBSERVABILITY_LOG_DIRECTORY=/tmp/lifeos-observability

Start each service with its normal local secrets and redirect only its ECS stdout to a dedicated
file, for example gateway.log, identity.log, or task-goal.log in that directory. Promtail tails
/var/log/lifeos/*.log from a read-only mount. Do not redirect credentials or arbitrary shell output
into those files.

A future containerized service can opt into local log collection only with this label:

    labels:
      com.lifeos.observability.logs: "true"

Promtail drops every container without that exact label. A production log agent must instead use the
platform’s supported read-only workload-log integration; it must not mount the Docker socket.

## Verify an Epic 2 request

After the services are running and a valid authenticated gateway request reaches /api/v1/goals
(with the host-process metrics workflow on Docker Desktop, or equivalent private deployment
networking on Linux):

1. In Prometheus, confirm the lifeos-gateway, lifeos-identity, and lifeos-task-goal jobs are up.
   Each job scrapes only /actuator/prometheus on its private management port.
2. Open Grafana’s **LifeOS / LifeOS Epic 2 Gateway** dashboard to inspect request rate, p95 latency,
   in-flight requests, upstream failures, and rate-limit rejections.
3. In Tempo Explore, find the trace beginning with lifeos-gateway. The protected goal path should
   include the gateway’s identity validation and task-goal’s identity calls when those branches run.
4. From a matching ECS log line in Loki, use the TraceID derived field to open its Tempo trace.
5. Deliberately exercise a controlled downstream failure only in a local environment. The
   GatewayUpstreamFailures rule should become pending after two minutes; no alert is routed
   automatically because the local profile intentionally has no Alertmanager.

## Operate the GraphQL dashboard

Both dashboard transports use an aggregate deadline and independently admitted, no-wait circuits
and bulkheads for each dependency. These are separate from ordinary gateway proxy routes. Source
calls use the smaller of their own budget and the remaining aggregate budget. The gateway issues
one application-level attempt per read.

| Environment setting | Default | Effect |
| --- | --- | --- |
| `LIFEOS_GATEWAY_DASHBOARD_SOURCE_TIMEOUT` | 2s | Time for each source, including both REST Finance reads |
| `LIFEOS_GATEWAY_DASHBOARD_AGGREGATE_TIMEOUT` | 2500ms | Time before the fan-out cancels outstanding work |
| `LIFEOS_GATEWAY_UPSTREAM_MAX_CONCURRENT_REQUESTS` | 64 | Permits for each dedicated source |
| `LIFEOS_GATEWAY_UPSTREAM_FAILURE_THRESHOLD` | 5 | Consecutive source failures before opening its circuit |
| `LIFEOS_GATEWAY_UPSTREAM_CIRCUIT_OPEN_DURATION` | 10s | Time before allowing a single health probe |
| `LIFEOS_GATEWAY_DASHBOARD_GRPC_ENABLED` | false | Uses gRPC for all dashboard sources when enabled |

Both timeout settings allow 1ms–10s. The former `LIFEOS_GATEWAY_DASHBOARD_GRPC_DEADLINE` setting
still supplies the source budget when the new setting is absent. The default REST transport forwards
the authenticated bearer only to the configured owner-scoped Task, Calendar, and Finance endpoints.
It limits connects to 500ms, reads to the remaining source budget, and each upstream response to
512 KiB. Finance budget and transaction reads share one deadline and have separate permits and
circuits. A transaction failure or open transaction circuit leaves budget admission and the
successful budget count available. Deploy Task, Calendar, and Finance with their compact
dashboard projections before rolling out the gateway REST adapter. Ingress and response
serialization each admit up to 64 concurrent bounded buffers per gateway.

Before enabling gRPC, provision the three service hosts, trust roots, client certificates, and
workload tokens. Enable dashboard gRPC and TLS on all three client channels before startup.

```dotenv
LIFEOS_GATEWAY_DASHBOARD_GRPC_ENABLED=true
LIFEOS_GATEWAY_TASK_GRPC_TLS_ENABLED=true
LIFEOS_GATEWAY_CALENDAR_GRPC_TLS_ENABLED=true
LIFEOS_GATEWAY_FINANCE_GRPC_TLS_ENABLED=true
```

Configure each variable below for `<SOURCE>` values `TASK`, `CALENDAR`, and `FINANCE`.

| Gateway variable | Value |
| --- | --- |
| `LIFEOS_GATEWAY_<SOURCE>_GRPC_HOST` | Service DNS name that matches the server certificate |
| `LIFEOS_GATEWAY_<SOURCE>_GRPC_PORT` | Service gRPC port (Task 10082, Calendar 10085, Finance 10086 by default) |
| `LIFEOS_GATEWAY_<SOURCE>_GRPC_CERTIFICATE_CHAIN` | Path to the gateway client certificate chain |
| `LIFEOS_GATEWAY_<SOURCE>_GRPC_PRIVATE_KEY` | Path to the matching client private key |
| `LIFEOS_GATEWAY_<SOURCE>_GRPC_TRUST_CERTIFICATE_COLLECTION` | Path to the trusted server CA certificates |
| `LIFEOS_GATEWAY_<SOURCE>_GRPC_WORKLOAD_TOKEN` | Separate workload credential supplied through secret management |

Each generated v1 request includes the validated account UUID as both the account key and the
personal tenant key, plus the bounded period and correlation metadata. Each source requires
mTLS and its workload credential. The gateway also passes the validated session facts and opaque
Identity proof in gRPC metadata. Each producer uses them to obtain the caller's ordinary list
authorization from Identity before reading its scoped projection. A failing gRPC source leaves
the other sources' results available. Deploy the three updated producers and gateway together
when enabling gRPC so both ends support the caller proof and coverage flags.

Use the `gateway.dashboard.source` observation (Prometheus `gateway_dashboard_source_seconds`)
to inspect source latency and counts by the fixed `source` and `outcome` tags. Finance is tagged
`finance` for gRPC and `finance_budgets` and `finance_transactions` for REST. Inspect
`timeout`, `bulkhead_rejected`, and `circuit_open` outcomes alongside `failed` and `available`.
The same observation creates a source span and the gateway propagates W3C trace context and
correlation metadata on both transports. Use the ingress correlation ID to investigate a partial
response. The gateway omits downstream exceptions, credentials, raw queries, and account and tenant
selectors from these diagnostics.

## Configuration checks

Run the static contract test without Docker, network access, service secrets, or running services:

    bash scripts/verify-observability-stack.sh

Validate the normal Compose path without a Grafana credential, then validate the observability
profile with one:

    docker compose --env-file infrastructure/docker-compose/.env \
      -f infrastructure/docker-compose/docker-compose.yml config -q

    GRAFANA_ADMIN_PASSWORD=local-validation-only \
      docker compose --env-file infrastructure/docker-compose/.env \
      -f infrastructure/docker-compose/docker-compose.yml \
      --profile observability config -q

The static test validates YAML/JSON syntax and critical topology invariants. It cannot prove image
runtime compatibility, real service reachability, or trace/log completeness; perform the preceding
end-to-end check before treating a deployment as observability-ready.
