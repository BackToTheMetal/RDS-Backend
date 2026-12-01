LOCK TABLE mpslab.commits, mpslab.commit_roots IN SHARE ROW EXCLUSIVE MODE;

CREATE TABLE mpslab.root_catalogs (
    repo_id uuid NOT NULL REFERENCES mpslab.repositories(id) ON DELETE CASCADE,
    id uuid NOT NULL,
    PRIMARY KEY (repo_id, id)
);

CREATE TABLE mpslab.root_catalog_entries (
    repo_id uuid NOT NULL,
    catalog_id uuid NOT NULL,
    root_id text NOT NULL,
    folder text NOT NULL,
    label text NOT NULL,
    concept text NOT NULL,
    sort_position bigint NOT NULL CHECK (sort_position > 0),
    PRIMARY KEY (repo_id, catalog_id, root_id),
    UNIQUE (repo_id, catalog_id, sort_position),
    FOREIGN KEY (repo_id, catalog_id) REFERENCES mpslab.root_catalogs(repo_id, id) ON DELETE CASCADE
);

CREATE TABLE mpslab.commit_root_catalogs (
    repo_id uuid NOT NULL,
    commit_id uuid NOT NULL,
    catalog_id uuid NOT NULL,
    PRIMARY KEY (repo_id, commit_id),
    FOREIGN KEY (repo_id, commit_id) REFERENCES mpslab.commits(repo_id, id) ON DELETE CASCADE,
    FOREIGN KEY (repo_id, catalog_id) REFERENCES mpslab.root_catalogs(repo_id, id) DEFERRABLE INITIALLY DEFERRED
);
CREATE INDEX commit_root_catalogs_by_catalog ON mpslab.commit_root_catalogs(repo_id, catalog_id);

-- Both layouts use a NULL folder for a root deletion.
CREATE FUNCTION mpslab.attach_root_catalog(repository uuid, revision uuid, first_parent uuid)
RETURNS void LANGUAGE plpgsql AS $$
DECLARE
    parent_catalog uuid;
    catalog uuid;
BEGIN
    IF first_parent IS NOT NULL THEN
        SELECT catalog_id INTO STRICT parent_catalog FROM mpslab.commit_root_catalogs
        WHERE repo_id = repository AND commit_id = first_parent;
    END IF;
    catalog := parent_catalog;
    IF parent_catalog IS NULL OR EXISTS (
        SELECT 1 FROM mpslab.commit_roots delta
        LEFT JOIN mpslab.root_catalog_entries entry ON entry.repo_id = delta.repo_id
            AND entry.catalog_id = parent_catalog AND entry.root_id = delta.root_id
        WHERE delta.repo_id = repository AND delta.commit_id = revision
          AND (entry.folder, entry.label, entry.concept) IS DISTINCT FROM (delta.folder, delta.label, delta.concept)
    ) THEN
        catalog := revision;
        INSERT INTO mpslab.root_catalogs(repo_id, id) VALUES (repository, catalog);
        INSERT INTO mpslab.root_catalog_entries(repo_id, catalog_id, root_id, folder, label, concept, sort_position)
        WITH delta AS (
            SELECT root_id, folder, label, concept FROM mpslab.commit_roots
            WHERE repo_id = repository AND commit_id = revision
        ), visible AS (
            SELECT entry.root_id, entry.folder, entry.label, entry.concept
            FROM mpslab.root_catalog_entries entry
            WHERE entry.repo_id = repository AND entry.catalog_id = parent_catalog
              AND NOT EXISTS (SELECT 1 FROM delta WHERE delta.root_id = entry.root_id)
            UNION ALL
            SELECT root_id, folder, label, concept FROM delta WHERE folder IS NOT NULL
        )
        SELECT repository, catalog, root_id, folder, label, concept,
               row_number() OVER (ORDER BY folder COLLATE "C", label COLLATE "C", root_id COLLATE "C")
        FROM visible;
    END IF;
    INSERT INTO mpslab.commit_root_catalogs(repo_id, commit_id, catalog_id) VALUES (repository, revision, catalog);
END;
$$;

-- Walk first parents in dependency order even if commit timestamps are out of order.
CREATE TEMP TABLE root_catalog_backfill ON COMMIT DROP AS SELECT repo_id, id, parent_id FROM mpslab.commits;
CREATE INDEX ON pg_temp.root_catalog_backfill(repo_id, parent_id);
ANALYZE pg_temp.root_catalog_backfill;

DO $$
DECLARE
    revision record;
    linked bigint := 0;
BEGIN
    FOR revision IN
        WITH RECURSIVE ordered(repo_id, id, parent_id, depth) AS (
            SELECT repo_id, id, parent_id, 0 FROM pg_temp.root_catalog_backfill WHERE parent_id IS NULL
            UNION ALL
            SELECT child.repo_id, child.id, child.parent_id, parent.depth + 1
            FROM ordered parent
            JOIN LATERAL (
                SELECT repo_id, id, parent_id FROM pg_temp.root_catalog_backfill
                WHERE repo_id = parent.repo_id AND parent_id = parent.id OFFSET 0
            ) child ON true
        )
        SELECT repo_id, id, parent_id FROM ordered ORDER BY depth
    LOOP
        PERFORM mpslab.attach_root_catalog(revision.repo_id, revision.id, revision.parent_id);
        linked := linked + 1;
    END LOOP;
    IF linked <> (SELECT count(*) FROM pg_temp.root_catalog_backfill) THEN
        RAISE EXCEPTION 'Root catalog migration could not resolve the first-parent history';
    END IF;
END;
$$;

-- A commit and its catalog link are published in the same transaction.
ALTER TABLE mpslab.commits ADD CONSTRAINT commits_catalog_link
    FOREIGN KEY (repo_id, id) REFERENCES mpslab.commit_root_catalogs(repo_id, commit_id) DEFERRABLE INITIALLY DEFERRED;

DO $$
DECLARE
    watched record;
BEGIN
    FOR watched IN
        SELECT * FROM (VALUES
            ('root_catalogs', 'repo_id,id'),
            ('root_catalog_entries', 'repo_id,catalog_id,root_id'),
            ('commit_root_catalogs', 'repo_id,commit_id')
        ) AS tables(name, primary_key)
    LOOP
        EXECUTE format('CREATE TABLE mpslab.%I (
            event_id bigint PRIMARY KEY DEFAULT nextval(''mpslab.recording_event_id''),
            recording_id bigint NOT NULL REFERENCES mpslab.recordings(id),
            row_key jsonb NOT NULL,
            operation text NOT NULL CHECK (operation IN (''INSERT'', ''UPDATE'', ''DELETE'')),
            before_row jsonb,
            after_row jsonb,
            transaction_id text NOT NULL
        )', 'rec_' || watched.name);
        EXECUTE format('CREATE INDEX ON mpslab.%I (recording_id, event_id)', 'rec_' || watched.name);
        EXECUTE format('CREATE TRIGGER preserve_recorded_rows BEFORE UPDATE OR DELETE OR TRUNCATE ON mpslab.%I '
                       'FOR EACH STATEMENT EXECUTE FUNCTION mpslab.reject_event_change()', 'rec_' || watched.name);
        EXECUTE format('CREATE TRIGGER recording_boundary BEFORE INSERT OR UPDATE OR DELETE ON mpslab.%I '
                       'FOR EACH STATEMENT EXECUTE FUNCTION mpslab.lock_recording()', watched.name);
        EXECUTE format('CREATE TRIGGER recording_change AFTER INSERT OR UPDATE OR DELETE ON mpslab.%I '
                       'FOR EACH ROW EXECUTE FUNCTION mpslab.capture_row(%L)', watched.name, watched.primary_key);
    END LOOP;
END;
$$;
