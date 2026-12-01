LOCK TABLE mpslab.node_values, mpslab.node_locations, mpslab.block_versions,
    mpslab.rec_node_values, mpslab.rec_node_locations IN ACCESS EXCLUSIVE MODE;

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM mpslab.node_values)
        OR EXISTS (SELECT 1 FROM mpslab.node_locations WHERE value_hash IS NOT NULL)
        OR EXISTS (SELECT 1 FROM mpslab.rec_node_values)
        OR EXISTS (
            SELECT 1 FROM mpslab.rec_node_locations
            WHERE before_row ->> 'value_hash' IS NOT NULL OR after_row ->> 'value_hash' IS NOT NULL
        )
        OR EXISTS (
            SELECT 1 FROM mpslab.block_versions b
            CROSS JOIN LATERAL jsonb_each(b.payload) n
            WHERE n.value -> 'properties' IS NULL OR n.value -> 'properties' = 'null'::jsonb
        )
    THEN
        RETURN;
    END IF;

    ALTER TABLE mpslab.node_locations DROP COLUMN value_hash;
    DROP TABLE mpslab.rec_node_values;
    DROP TABLE mpslab.node_values;
END;
$$;
