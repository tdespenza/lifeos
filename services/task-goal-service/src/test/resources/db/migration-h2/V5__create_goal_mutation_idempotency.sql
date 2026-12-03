CREATE TABLE goal_mutation_idempotency (
    id UUID NOT NULL,
    actor_account_id UUID NOT NULL,
    tenant_id VARCHAR(255) NOT NULL,
    goal_id UUID NOT NULL,
    operation VARCHAR(16) NOT NULL,
    idempotency_key_hash VARCHAR(64) NOT NULL,
    request_fingerprint VARCHAR(64) NOT NULL,
    expected_version BIGINT NOT NULL,
    state VARCHAR(16) NOT NULL,
    result_title VARCHAR(255),
    result_status VARCHAR(16),
    result_version BIGINT,
    result_created_at TIMESTAMP WITH TIME ZONE,
    result_updated_at TIMESTAMP WITH TIME ZONE,
    result_completed_at TIMESTAMP WITH TIME ZONE,
    result_archived_at TIMESTAMP WITH TIME ZONE,
    result_priority INTEGER,
    result_due_at TIMESTAMP WITH TIME ZONE,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    completed_at TIMESTAMP WITH TIME ZONE,
    CONSTRAINT pk_goal_mutation_idempotency PRIMARY KEY (id),
    CONSTRAINT uk_goal_mutation_idempotency_scope_key
        UNIQUE (actor_account_id, tenant_id, goal_id, operation, idempotency_key_hash),
    CONSTRAINT ck_goal_mutation_idempotency_state CHECK (state IN ('PENDING', 'COMPLETED')),
    CONSTRAINT ck_goal_mutation_idempotency_operation CHECK (operation IN ('UPDATE', 'COMPLETE', 'ARCHIVE'))
);

CREATE INDEX idx_goal_mutation_idempotency_goal
    ON goal_mutation_idempotency (goal_id);
