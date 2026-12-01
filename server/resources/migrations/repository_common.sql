CREATE TABLE mpslab.repositories (
    id uuid PRIMARY KEY,
    name text NOT NULL UNIQUE,
    model_ref text NOT NULL UNIQUE
);

CREATE TABLE mpslab.commits (
    repo_id uuid NOT NULL REFERENCES mpslab.repositories(id) ON DELETE CASCADE,
    id uuid NOT NULL,
    parent_id uuid,
    message text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    edit_count integer NOT NULL CHECK (edit_count >= 0),
    PRIMARY KEY (repo_id, id),
    FOREIGN KEY (repo_id, parent_id) REFERENCES mpslab.commits(repo_id, id) DEFERRABLE INITIALLY DEFERRED
);

CREATE TABLE mpslab.branches (
    repo_id uuid NOT NULL REFERENCES mpslab.repositories(id) ON DELETE CASCADE,
    id uuid NOT NULL,
    name text NOT NULL,
    head_id uuid NOT NULL,
    PRIMARY KEY (repo_id, id),
    UNIQUE (repo_id, name),
    FOREIGN KEY (repo_id, head_id) REFERENCES mpslab.commits(repo_id, id) DEFERRABLE INITIALLY DEFERRED
);
