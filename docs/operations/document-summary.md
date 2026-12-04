# Document summary operations

Summary generation requires Profile `DOCUMENTS` consent, an enabled reviewed assistant provider,
Identity authorization, and an independently configured assistant-to-Vault workload credential.
Set `assistant.vault.base-url`, `assistant.vault.workload-identity` and
`assistant.vault.workload-token` in the assistant and matching
`document-vault.assistant-projection.workload-identity` and `workload-token` in Vault. Both token
defaults are empty and fail closed. Use HTTPS outside loopback and keep the internal evidence route
private. Configure the existing assistant and Vault Identity credentials separately.

Only complete nonblank UTF-8 plain text, CSV and Markdown objects up to 8,192 bytes and the
configured prompt budget are supported. Results are ephemeral, and source IDs describe the
original chunks; the provider receives safety-redacted text. Vault metadata changes during the
read cause a retryable failure. There is no historical-version read or malware scanner. Production
requires a reviewed object-store read adapter and provider; the bundled local store is for
development only. See [ADR-052](../adr/ADR-052-authorized-document-summary-evidence.md).

The low-cardinality `lifeos.ai_assistant.document_summary` timer reports outcomes, including
`AUDIT_UNAVAILABLE`; the durable assistant audit records the template, source IDs, provider and
outcome. Neither records document text. Inspect the configured private management endpoint and
audit database through deployment-approved access.

Focused local checks with an isolated home and scratch data may run the Gradle tasks
`:services:document-vault-service:test`, `:services:document-vault-service:contractTest`,
`:services:ai-assistant-service:test`, and `:services:ai-assistant-service:contractTest` with
appropriate `--tests` filters. Full gateway and production-provider verification require a
separately isolated deployment; service contract tests alone do not prove those environments.
