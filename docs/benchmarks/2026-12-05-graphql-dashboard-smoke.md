# GraphQL DashboardV1 smoke benchmark

Measured on 2026-12-05 on an Apple M4 Max (arm64 macOS, 128 GiB) with Temurin 25.0.3.
The test sends authenticated JSON POST requests over HTTP/1.1 to the gateway's embedded Tomcat
through a temporary Unix socket. Every sample opens a new socket and measures the time from
connection through receipt of the full response. Payload sizes count JSON body bytes only.
Authentication and rate-limit decisions use controlled doubles. The default REST adapter builds
the actual requests and consumes synthetic source responses through the JDK body handler.
Task and Calendar fixtures use the compact dashboard projection shapes. Finance uses the
producers' `items` envelope for both pages.

Run with a Java 25 toolchain. The fixture uses four concurrent HTTP callers, eight permits per
source, and a circuit failure threshold of 100 so every measured stall exercises the deadline.
It warms up with 20 complete requests, then measures 120 complete requests and 24 requests with a
stalled Finance transaction read. The fixture configures a 500 ms aggregate deadline and a 1,200 ms
source budget. It checks the response status and completion state on every request. The median
stalled-response latency must fall between 400 ms and 900 ms. Percentiles are nearest rank.

```bash
LIFEOS_DASHBOARD_BENCHMARK=1 \
LIFEOS_GATEWAY_UPSTREAM_MAX_CONCURRENT_REQUESTS=8 \
LIFEOS_GATEWAY_UPSTREAM_FAILURE_THRESHOLD=100 \
./gradlew :services:gateway-service:test \
  --tests '*DashboardGraphQlContractTest.localSocketBenchmark'
```

| Scenario | Samples | p50 | p95 | p99 | JSON payload |
| --- | ---: | ---: | ---: | ---: | ---: |
| All sources available | 120 | 7.48 ms | 27.27 ms | 76.73 ms | 552–555 bytes |
| Finance transaction read stalled | 24 | 507.88 ms | 518.47 ms | 518.61 ms | 549 bytes |

Every forced stall returned `PARTIAL` and retained the budget count. The measurements cover gateway HTTP, GraphQL execution,
composition, and response serialization with synthetic dependency timing. Deployment latency,
database performance, and live mTLS require a representative environment and workload.
