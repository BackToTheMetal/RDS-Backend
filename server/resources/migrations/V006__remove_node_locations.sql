DO $$
BEGIN
    IF to_regclass('mpslab.node_values') IS NOT NULL THEN
        CREATE TABLE mpslab.legacy_node_value_links (
            repo_id uuid NOT NULL,
            commit_id uuid NOT NULL,
            root_id text NOT NULL,
            node_id text NOT NULL,
            value_hash text,
            PRIMARY KEY (repo_id, commit_id, root_id, node_id),
            FOREIGN KEY (repo_id, commit_id) REFERENCES mpslab.commits(repo_id, id) ON DELETE CASCADE,
            FOREIGN KEY (repo_id, value_hash) REFERENCES mpslab.node_values(repo_id, hash) DEFERRABLE INITIALLY DEFERRED
        );

        -- Preserve detached properties and the later revisions that clear their links.
        INSERT INTO mpslab.legacy_node_value_links (repo_id, commit_id, root_id, node_id, value_hash)
        SELECT n.repo_id, n.commit_id, n.root_id, n.node_id, n.value_hash
        FROM mpslab.node_locations n
        JOIN (
            SELECT DISTINCT repo_id, root_id, node_id
            FROM mpslab.node_locations WHERE value_hash IS NOT NULL
        ) external USING (repo_id, root_id, node_id);
    END IF;
END;
$$;

DROP TABLE mpslab.rec_node_locations;
DROP TABLE mpslab.node_locations;
