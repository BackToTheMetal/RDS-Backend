-- A legacy upgrade may have backfilled links earlier in this same migration transaction.
SET CONSTRAINTS ALL IMMEDIATE;

-- Payload deletion checks the reverse reference for every deleted version during reset.
CREATE INDEX commit_blocks_by_version ON mpslab.commit_blocks(repo_id, version_hash)
    WHERE version_hash IS NOT NULL;

DO $$
BEGIN
    IF to_regclass('mpslab.legacy_node_value_links') IS NOT NULL THEN
        CREATE INDEX legacy_node_value_links_by_value ON mpslab.legacy_node_value_links(repo_id, value_hash)
            WHERE value_hash IS NOT NULL;
    END IF;
END;
$$;
