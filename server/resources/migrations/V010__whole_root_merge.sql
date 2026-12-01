ALTER TABLE mpslab.commits
    ADD COLUMN merge_parent_id uuid,
    ADD FOREIGN KEY (repo_id, merge_parent_id) REFERENCES mpslab.commits(repo_id, id) DEFERRABLE INITIALLY DEFERRED,
    ADD CHECK (merge_parent_id IS NULL OR (parent_id IS NOT NULL AND merge_parent_id <> parent_id));
