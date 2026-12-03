-- V9 creates the planning tables. Add their domain constraints after that baseline migration.
ALTER TABLE habit
    ADD CONSTRAINT ck_habit_cadence CHECK (cadence IN ('DAILY', 'WEEKLY'));

ALTER TABLE habit_occurrence
    ADD CONSTRAINT uk_habit_occurrence_date
        UNIQUE (habit_id, owner_account_id, tenant_id, occurrence_date);

ALTER TABLE habit_occurrence
    ADD CONSTRAINT fk_habit_occurrence_habit
        FOREIGN KEY (habit_id) REFERENCES habit (id) ON DELETE RESTRICT;

ALTER TABLE routine
    ADD CONSTRAINT ck_routine_cadence CHECK (cadence IN ('DAILY', 'WEEKLY', 'MONTHLY'));

ALTER TABLE routine_occurrence
    ADD CONSTRAINT uk_routine_occurrence_date
        UNIQUE (routine_id, owner_account_id, tenant_id, occurrence_date);

ALTER TABLE routine_occurrence
    ADD CONSTRAINT fk_routine_occurrence_routine
        FOREIGN KEY (routine_id) REFERENCES routine (id) ON DELETE RESTRICT;

ALTER TABLE goal_milestone
    ADD CONSTRAINT fk_goal_milestone_goal
        FOREIGN KEY (goal_id) REFERENCES goal (id) ON DELETE RESTRICT;

ALTER TABLE planning_command_idempotency
    ADD CONSTRAINT ck_planning_command_state CHECK (
        (state = 'PENDING' AND response_snapshot IS NULL AND completed_at IS NULL)
        OR (state = 'COMPLETED' AND response_snapshot IS NOT NULL AND completed_at IS NOT NULL)
    );
