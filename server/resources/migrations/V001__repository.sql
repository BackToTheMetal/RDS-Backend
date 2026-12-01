CREATE TABLE mpslab.root_versions (
    repo_id uuid NOT NULL REFERENCES mpslab.repositories(id) ON DELETE CASCADE,
    hash text NOT NULL CHECK (length(hash) = 64),
    tree jsonb NOT NULL,
    PRIMARY KEY (repo_id, hash)
);

CREATE TABLE mpslab.commit_roots (
    repo_id uuid NOT NULL,
    commit_id uuid NOT NULL,
    root_id text NOT NULL,
    version_hash text,
    folder text,
    label text,
    concept text,
    PRIMARY KEY (repo_id, commit_id, root_id),
    FOREIGN KEY (repo_id, commit_id) REFERENCES mpslab.commits(repo_id, id) ON DELETE CASCADE,
    FOREIGN KEY (repo_id, version_hash) REFERENCES mpslab.root_versions(repo_id, hash) DEFERRABLE INITIALLY DEFERRED,
    CHECK ((version_hash IS NULL AND folder IS NULL AND label IS NULL AND concept IS NULL)
        OR (version_hash IS NOT NULL AND folder IS NOT NULL AND label IS NOT NULL AND concept IS NOT NULL))
);

CREATE INDEX commit_roots_by_root ON mpslab.commit_roots(repo_id, root_id, commit_id);
