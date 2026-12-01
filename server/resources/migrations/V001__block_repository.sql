ALTER TABLE mpslab.commits
    ADD COLUMN merge_parent_id uuid,
    ADD FOREIGN KEY (repo_id, merge_parent_id) REFERENCES mpslab.commits(repo_id, id) DEFERRABLE INITIALLY DEFERRED,
    ADD CHECK (merge_parent_id IS NULL OR (parent_id IS NOT NULL AND merge_parent_id <> parent_id));

CREATE TABLE mpslab.commit_roots (
    repo_id uuid NOT NULL,
    commit_id uuid NOT NULL,
    root_id text NOT NULL,
    deleted boolean NOT NULL,
    folder text,
    label text,
    concept text,
    PRIMARY KEY (repo_id, commit_id, root_id),
    FOREIGN KEY (repo_id, commit_id) REFERENCES mpslab.commits(repo_id, id) ON DELETE CASCADE,
    CHECK ((deleted AND folder IS NULL AND label IS NULL AND concept IS NULL)
        OR (NOT deleted AND folder IS NOT NULL AND label IS NOT NULL AND concept IS NOT NULL))
);

CREATE TABLE mpslab.block_anchors (
    repo_id uuid NOT NULL REFERENCES mpslab.repositories(id) ON DELETE CASCADE,
    root_id text NOT NULL,
    block_id text NOT NULL,
    PRIMARY KEY (repo_id, root_id, block_id)
);

CREATE TABLE mpslab.block_versions (
    repo_id uuid NOT NULL REFERENCES mpslab.repositories(id) ON DELETE CASCADE,
    hash text NOT NULL CHECK (length(hash) = 64),
    payload jsonb NOT NULL CHECK (jsonb_typeof(payload) = 'object'),
    payload_bytes integer NOT NULL CHECK (payload_bytes > 0),
    PRIMARY KEY (repo_id, hash)
);

-- An absent version hash records the removal of an anchor from the snapshot.
CREATE TABLE mpslab.commit_blocks (
    repo_id uuid NOT NULL,
    commit_id uuid NOT NULL,
    root_id text NOT NULL,
    block_id text NOT NULL,
    version_hash text,
    PRIMARY KEY (repo_id, commit_id, root_id, block_id),
    FOREIGN KEY (repo_id, commit_id) REFERENCES mpslab.commits(repo_id, id) ON DELETE CASCADE,
    FOREIGN KEY (repo_id, root_id, block_id) REFERENCES mpslab.block_anchors(repo_id, root_id, block_id) DEFERRABLE INITIALLY DEFERRED,
    FOREIGN KEY (repo_id, version_hash) REFERENCES mpslab.block_versions(repo_id, hash) DEFERRABLE INITIALLY DEFERRED
);

CREATE TABLE mpslab.node_values (
    repo_id uuid NOT NULL REFERENCES mpslab.repositories(id) ON DELETE CASCADE,
    hash text NOT NULL CHECK (length(hash) = 64),
    properties jsonb NOT NULL CHECK (jsonb_typeof(properties) = 'array'),
    PRIMARY KEY (repo_id, hash)
);

CREATE TABLE mpslab.node_locations (
    repo_id uuid NOT NULL,
    commit_id uuid NOT NULL,
    root_id text NOT NULL,
    node_id text NOT NULL,
    block_id text,
    parent_id text,
    order_key bigint,
    value_hash text,
    PRIMARY KEY (repo_id, commit_id, root_id, node_id),
    FOREIGN KEY (repo_id, commit_id) REFERENCES mpslab.commits(repo_id, id) ON DELETE CASCADE,
    FOREIGN KEY (repo_id, root_id, block_id) REFERENCES mpslab.block_anchors(repo_id, root_id, block_id) DEFERRABLE INITIALLY DEFERRED,
    FOREIGN KEY (repo_id, value_hash) REFERENCES mpslab.node_values(repo_id, hash) DEFERRABLE INITIALLY DEFERRED,
    CHECK ((block_id IS NULL AND parent_id IS NULL AND order_key IS NULL AND value_hash IS NULL)
        OR (block_id IS NOT NULL AND order_key IS NOT NULL
            AND ((parent_id IS NULL AND order_key = 0) OR (parent_id IS NOT NULL AND order_key > 0))))
);

CREATE INDEX commit_roots_by_root ON mpslab.commit_roots(repo_id, root_id, commit_id);
CREATE INDEX commit_blocks_by_anchor ON mpslab.commit_blocks(repo_id, root_id, block_id, commit_id);
CREATE INDEX node_locations_by_node ON mpslab.node_locations(repo_id, root_id, node_id, commit_id);
