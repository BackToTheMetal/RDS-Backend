CREATE FUNCTION mpslab.reject_event_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Recorded row changes are append-only' USING ERRCODE = '55000';
END;
$$;

DO $$
DECLARE
    name text;
BEGIN
    FOR name IN
        SELECT table_name FROM information_schema.tables
        WHERE table_schema = 'mpslab' AND starts_with(table_name, 'rec_')
    LOOP
        EXECUTE format('CREATE TRIGGER preserve_recorded_rows BEFORE UPDATE OR DELETE OR TRUNCATE ON mpslab.%I '
                       'FOR EACH STATEMENT EXECUTE FUNCTION mpslab.reject_event_change()', name);
    END LOOP;
END;
$$;
