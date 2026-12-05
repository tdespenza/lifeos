ALTER TABLE trust_digest_anchor_request DROP CONSTRAINT ck_trust_digest_anchor_state;
ALTER TABLE trust_digest_anchor_request DROP CONSTRAINT ck_trust_digest_anchor_receipt;
ALTER TABLE trust_digest_anchor_request ADD COLUMN root_due_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE trust_digest_anchor_request ADD COLUMN root_lease_token UUID;
ALTER TABLE trust_digest_anchor_request ADD COLUMN root_lease_until TIMESTAMP WITH TIME ZONE;
ALTER TABLE trust_digest_anchor_request ADD COLUMN root_attempts INTEGER NOT NULL DEFAULT 0;
ALTER TABLE trust_digest_anchor_request ADD COLUMN root_event_id UUID;
ALTER TABLE trust_digest_anchor_request ADD COLUMN root_traceparent VARCHAR(55);
ALTER TABLE trust_digest_anchor_request ADD CONSTRAINT ck_trust_digest_anchor_kind CHECK (
        (subject_type = 'MERKLE_ROOT' AND subject_id = '00000000-0000-0000-0000-000000000000'
            AND subject_version = 0 AND state IN ('PENDING', 'SUBMITTED', 'CONFIRMED', 'FAILED', 'INDETERMINATE'))
        OR (subject_type <> 'MERKLE_ROOT' AND state IN ('PENDING_EXTERNAL_ANCHOR', 'SUBMITTING', 'CONFIRMED', 'FAILED'))
    );
ALTER TABLE trust_digest_anchor_request ADD CONSTRAINT ck_trust_digest_anchor_receipt CHECK (
        (state = 'CONFIRMED' AND transaction_hash IS NOT NULL AND block_number IS NOT NULL AND block_number >= 0)
        OR (state <> 'CONFIRMED' AND block_number IS NULL
            AND (transaction_hash IS NULL OR (subject_type = 'MERKLE_ROOT' AND state <> 'PENDING')))
    );

CREATE INDEX idx_trust_root_due ON trust_digest_anchor_request (root_due_at, request_id);

CREATE TABLE trust_root_anchor_outbox (
    event_id UUID PRIMARY KEY,
    request_id UUID NOT NULL UNIQUE REFERENCES trust_digest_anchor_request (request_id),
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    due_at TIMESTAMP WITH TIME ZONE NOT NULL,
    attempts INTEGER NOT NULL DEFAULT 0,
    lease_token UUID,
    lease_until TIMESTAMP WITH TIME ZONE,
    published_at TIMESTAMP WITH TIME ZONE,
    dead_at TIMESTAMP WITH TIME ZONE
);
CREATE INDEX idx_trust_root_outbox_due ON trust_root_anchor_outbox (due_at, event_id);
CREATE INDEX idx_trust_root_outbox_retention ON trust_root_anchor_outbox (published_at, event_id);

CREATE TABLE trust_root_anchor_signer (
    chain_id BIGINT NOT NULL,
    address VARCHAR(42) NOT NULL,
    active_request_id UUID UNIQUE REFERENCES trust_digest_anchor_request (request_id),
    minimum_nonce NUMERIC(20) NOT NULL DEFAULT 0,
    PRIMARY KEY (chain_id, address)
);

CREATE TABLE trust_root_anchor_transaction (
    request_id UUID PRIMARY KEY REFERENCES trust_digest_anchor_request (request_id),
    chain_id BIGINT NOT NULL,
    signer VARCHAR(42) NOT NULL,
    contract_address VARCHAR(42) NOT NULL,
    nonce NUMERIC(20) NOT NULL,
    signed_bytes BYTEA,
    confirmation_depth INTEGER NOT NULL,
    receipt_block BIGINT,
    receipt_block_hash VARCHAR(66),
    FOREIGN KEY (chain_id, signer) REFERENCES trust_root_anchor_signer (chain_id, address)
);
