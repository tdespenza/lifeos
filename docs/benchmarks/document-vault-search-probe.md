# Document Vault search query-plan probe

2026-12-04: Local scratch PostgreSQL, 20,000 synthetic rows for one owner and tenant, using
`EXPLAIN (ANALYZE, BUFFERS)` on a simplified table with the catalog and UUID primary-key indexes.
The ordered owner/tenant query with `LIMIT 10001` used the catalog index and took 1.481 ms;
a scoped three-ID batch used the primary-key bitmap index and took 0.024 ms. These are single
local observations, not application latency, production-scale performance, or recall measurements.
The PostgreSQL server listened only on a private Unix socket and was stopped after the probe.
