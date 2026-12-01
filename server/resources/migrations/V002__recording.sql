CREATE TABLE mpslab.recordings (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    state text NOT NULL CHECK (state IN ('ACTIVE', 'NOT ACTIVE')),
    started_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    stopped_at timestamptz,
    CHECK ((state = 'ACTIVE') = (stopped_at IS NULL))
);

CREATE UNIQUE INDEX one_active_recording ON mpslab.recordings(state) WHERE state = 'ACTIVE';

CREATE TABLE mpslab.recording_control (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    active_id bigint REFERENCES mpslab.recordings(id)
);
INSERT INTO mpslab.recording_control DEFAULT VALUES;

CREATE SEQUENCE mpslab.recording_event_id;

-- The coordinator takes this row FOR UPDATE. Writers hold FOR SHARE through commit.
-- The statement trigger also covers direct SQL and nested cascades.
CREATE FUNCTION mpslab.lock_recording() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM active_id FROM mpslab.recording_control WHERE singleton FOR SHARE;
    RETURN NULL;
END;
$$;

CREATE FUNCTION mpslab.capture_row() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    recording bigint;
    old_row jsonb;
    new_row jsonb;
    row_key jsonb;
BEGIN
    SELECT active_id INTO recording FROM mpslab.recording_control WHERE singleton;
    IF recording IS NULL THEN RETURN NULL; END IF;

    IF TG_OP <> 'INSERT' THEN old_row := to_jsonb(OLD); END IF;
    IF TG_OP <> 'DELETE' THEN new_row := to_jsonb(NEW); END IF;
    SELECT jsonb_object_agg(key, coalesce(new_row, old_row) -> key) INTO row_key
    FROM unnest(string_to_array(TG_ARGV[0], ',')) AS key;

    EXECUTE format('INSERT INTO mpslab.%I (recording_id, row_key, operation, before_row, after_row, transaction_id) '
                   'VALUES ($1, $2, $3, $4, $5, $6)', 'rec_' || TG_TABLE_NAME)
        USING recording, row_key, TG_OP, old_row, new_row, pg_current_xact_id()::text;
    RETURN NULL;
END;
$$;

DO $$
DECLARE
    watched record;
BEGIN
    FOR watched IN
        SELECT t.table_name, string_agg(k.column_name, ',' ORDER BY k.ordinal_position) AS key_columns
        FROM information_schema.table_constraints t
        JOIN information_schema.key_column_usage k
          USING (constraint_catalog, constraint_schema, constraint_name, table_catalog, table_schema, table_name)
        WHERE t.table_schema = 'mpslab' AND t.constraint_type = 'PRIMARY KEY'
          AND t.table_name NOT IN ('schema_migrations', 'recordings', 'recording_control')
        GROUP BY t.table_name
    LOOP
        EXECUTE format('CREATE TABLE mpslab.%I (
            event_id bigint PRIMARY KEY DEFAULT nextval(''mpslab.recording_event_id''),
            recording_id bigint NOT NULL REFERENCES mpslab.recordings(id),
            row_key jsonb NOT NULL,
            operation text NOT NULL CHECK (operation IN (''INSERT'', ''UPDATE'', ''DELETE'')),
            before_row jsonb,
            after_row jsonb,
            transaction_id text NOT NULL
        )', 'rec_' || watched.table_name);
        EXECUTE format('CREATE INDEX ON mpslab.%I (recording_id, event_id)', 'rec_' || watched.table_name);
        EXECUTE format('CREATE TRIGGER recording_boundary BEFORE INSERT OR UPDATE OR DELETE ON mpslab.%I '
                       'FOR EACH STATEMENT EXECUTE FUNCTION mpslab.lock_recording()', watched.table_name);
        EXECUTE format('CREATE TRIGGER recording_change AFTER INSERT OR UPDATE OR DELETE ON mpslab.%I '
                       'FOR EACH ROW EXECUTE FUNCTION mpslab.capture_row(%L)', watched.table_name, watched.key_columns);
    END LOOP;
END;
$$;
