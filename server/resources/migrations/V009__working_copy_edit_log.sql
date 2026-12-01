CREATE TABLE mpslab.working_copy_edit_log (
    repo_id uuid NOT NULL,
    branch_id uuid NOT NULL,
    base_head uuid NOT NULL,
    epoch uuid NOT NULL,
    batch_id uuid NOT NULL,
    base_revision bigint NOT NULL CHECK (base_revision >= 0),
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    submitted_edits jsonb NOT NULL,
    applied_edits jsonb NOT NULL,
    PRIMARY KEY (epoch, batch_id)
);

CREATE INDEX working_copy_edit_log_branch_time ON mpslab.working_copy_edit_log (repo_id, branch_id, recorded_at);

CREATE TRIGGER preserve_working_copy_edits BEFORE UPDATE OR DELETE ON mpslab.working_copy_edit_log
    FOR EACH STATEMENT EXECUTE FUNCTION mpslab.reject_event_change();
