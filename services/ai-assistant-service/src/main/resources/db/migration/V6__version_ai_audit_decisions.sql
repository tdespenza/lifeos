ALTER TABLE assistant_request_audit_event
    ALTER COLUMN retrieved_context_ids SET DATA TYPE VARCHAR(2367);

ALTER TABLE assistant_request_audit_event ADD COLUMN commitment_version INTEGER;

CREATE INDEX idx_assistant_audit_correlation_occurred
    ON assistant_request_audit_event (correlation_id, occurred_at, id);

ALTER TABLE assistant_request_audit_event ADD COLUMN returned_context_ids VARCHAR(295);
ALTER TABLE assistant_request_audit_event ADD COLUMN tool_confirmation_id UUID;
ALTER TABLE assistant_request_audit_event ADD COLUMN tool_result_id UUID;

CREATE INDEX idx_assistant_audit_confirmation_occurred
    ON assistant_request_audit_event (owner_account_id, tool_confirmation_id, occurred_at, id);
