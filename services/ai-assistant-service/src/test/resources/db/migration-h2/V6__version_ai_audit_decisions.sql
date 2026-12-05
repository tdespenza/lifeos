ALTER TABLE assistant_request_audit_event
    ALTER COLUMN retrieved_context_ids SET DATA TYPE VARCHAR(2367);

ALTER TABLE assistant_request_audit_event ADD COLUMN commitment_version INTEGER;

CREATE INDEX idx_assistant_audit_correlation_occurred
    ON assistant_request_audit_event (correlation_id, occurred_at, id);
