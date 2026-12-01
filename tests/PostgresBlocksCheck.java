package testbed.server;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static testbed.server.BlockFixtures.*;
import static testbed.server.BlockLayout.Block;
import static testbed.server.BlockLayout.PROPERTY_TYPE;
import static testbed.server.Database.prepare;
import static testbed.shared.Wire.*;

public final class PostgresBlocksCheck {
    private static final int LIMIT = 32 * 1024;

    public static void main(String[] args) throws SQLException {
        String url = System.getenv("TESTBED_PG_BLOCKS_TEST_URL");
        String user = System.getenv("TESTBED_PG_USER");
        String password = System.getenv().getOrDefault("TESTBED_PG_PASSWORD", "");
        if (url == null || user == null) throw new IllegalArgumentException("Configure an empty PostgreSQL verification database.");
        var db = new Database(url, user, password, true);
        db.migrate();
        db.migrate();
        checkPooledTransactions(db);
        var store = new PostgresStore(db, LIMIT);
        var inspector = new Inspector(db);
        require(store.repositories().isEmpty() && inspector.recordings(0, 1).items().isEmpty(), "Use an empty verification database.");
        try (var wrong = new Database(url, user, password)) {
            wrong.migrate();
            throw new AssertionError("The whole-root profile accepted the block database.");
        } catch (IllegalStateException wrongLayout) {
            require(wrongLayout.getMessage().contains("dedicated PostgreSQL database"), "Unexpected migration failure.");
        }

        checkOversizedChild(LIMIT);
        var repo = new Repository(UUID.randomUUID().toString(), "PostgreSQL Blocks verification", "synthetic-block-model");
        String id = repo.id();
        UUID repository = UUID.fromString(id);
        var single = node("single", 256 * 1024, List.of());
        var fixtures = List.of(wide(), large(), deep(1), single);
        var initial = store.initialize(repo, fixtures.stream().map(BlockFixtures::put).toList());
        String main = initial.id();
        var originals = store.snapshot(id, initial.head());
        require(originals.size() == fixtures.size(), "The initial snapshot missed roots.");
        for (var root : fixtures) require(root.equals(tree(store, id, initial.head(), root.id())), "The fixture did not round-trip: " + root.id());
        require(store.roots(id, initial.head(), 0, 10).items().size() == fixtures.size(), "Root pagination missed a fixture.");
        require(count(db, "SELECT count(*) FROM mpslab.block_versions WHERE payload_bytes > ?", LIMIT) == 1,
                "Only the large node should exceed the target in these fixtures.");
        requireInlineBlock(blockWritten(db, initial.head(), single.id()), single, LIMIT);
        require(count(db, """
                SELECT CASE WHEN to_regclass('mpslab.node_values') IS NULL AND to_regclass('mpslab.rec_node_values') IS NULL
                    AND to_regclass('mpslab.legacy_node_value_links') IS NULL
                    AND to_regclass('mpslab.node_locations') IS NULL AND to_regclass('mpslab.rec_node_locations') IS NULL
                    AND to_regclass('mpslab.block_anchors') IS NULL AND to_regclass('mpslab.rec_block_anchors') IS NULL
                    THEN 1 ELSE 0 END
                """) == 1, "The current schema should omit the retired tables.");
        require(inspector.tables().stream().noneMatch(table -> table.name().equals("node_values")
                || table.name().endsWith("node_locations") || table.name().endsWith("block_anchors")), "The inspector lists a retired table.");
        String initialBlocks = "SELECT count(*) FROM mpslab.commit_blocks WHERE commit_id = ? AND root_id = ?";
        UUID initialCommit = UUID.fromString(initial.head());
        require(count(db, initialBlocks, initialCommit, "wide") > 1, "The wide tree did not span blocks.");
        require(count(db, initialBlocks, initialCommit, "deep-1") > 1, "The deep tree did not span blocks.");
        for (int section = 1; section <= 3; section++) {
            for (int folder = 1; folder <= 3; folder++) {
                String anchor = "section-" + section + "-folder-" + folder;
                require(count(db, """
                        SELECT count(*) FROM mpslab.commit_blocks b
                        JOIN mpslab.block_versions p ON p.repo_id = b.repo_id AND p.hash = b.version_hash
                        WHERE b.root_id = 'large' AND b.commit_id = ? AND (
                            jsonb_exists(p.payload, ?) OR EXISTS (
                                SELECT 1 FROM jsonb_each(p.payload) n WHERE n.value ->> 'parent' = ?
                            )
                        )
                        """, initialCommit, anchor, anchor) == 1, "A fitting subtree crossed a block boundary.");
            }
        }
        System.out.println("Reconstructed the wide, nested, deep, and oversized single-node fixtures.");

        var session = inspector.start();
        var property = update(wide(), "wide-100", node -> rename(node, "wide changed"));
        var changed = publish(store, id, main, initial.head(), "Property edit", property);
        require(report(db, changed, "Property edit") == 1, "The property edit should change one block.");
        require(deltas(db, "commit_roots", changed) == 0, "The property edit copied root metadata.");
        require(tree(store, id, changed.id(), property.id()).equals(property), "The property edit did not round-trip.");

        var earlyChildren = new ArrayList<>(property.children());
        earlyChildren.addFirst(child(node("wide-inserted", 850, List.of())));
        var inserted = children(property, earlyChildren);
        var insertion = publish(store, id, main, changed.id(), "Early sibling insertion", inserted);
        require(report(db, insertion, "Early sibling insertion") == 2, "The insertion unexpectedly rewrote other blocks.");
        require(tree(store, id, insertion.id(), inserted.id()).equals(inserted), "The insert changed sibling order.");

        var moved = movedSubtree();
        var movement = publish(store, id, main, insertion.id(), "Subtree move", moved);
        require(report(db, movement, "Subtree move") == 2, "The move unexpectedly rewrote other blocks.");
        require(tree(store, id, movement.id(), moved.id()).equals(moved), "The move changed containment or order.");
        require(count(db, "SELECT count(*) FROM mpslab.block_versions WHERE payload_bytes > ?", LIMIT) == 1,
                "The normal edits produced an oversized block.");
        require(store.snapshot(id, initial.head()).equals(originals), "The first snapshot changed.");

        var oversized = resizeText(single, 384 * 1024);
        var overflow = publish(store, id, main, movement.id(), "Update oversized node", oversized);
        require(deltas(db, "commit_blocks", overflow) == 1 && deltas(db, "commit_roots", overflow) == 0,
                "Changing an inline value should write only its block.");
        requireInlineBlock(blockWritten(db, overflow.id(), oversized.id()), oversized, LIMIT);
        require(tree(store, id, overflow.id(), oversized.id()).equals(oversized), "The large property edit did not round-trip.");

        inspector.stop(session.id());
        var overlay = inspector.recordingRows(session.id(), "block_versions", null, null, null, 0, 250).items();
        require(overlay.stream().anyMatch(row -> row.change() == null) && overlay.stream().anyMatch(row -> row.change() != null),
                "Recorded versions should display with untouched rows.");
        require(inspector.recordingRows(session.id(), "block_versions", "CHANGED", null, null, 0, 250).items().size() == 6,
                "The recorder missed changed block payloads.");
        require(inspector.tables().stream().anyMatch(table -> table.name().equals("commit_blocks")
                && table.foreignKeys().stream().anyMatch(key -> key.targetTable().equals("block_versions"))),
                "Block revisions should still link to their payloads.");

        int commits = count(db, "SELECT count(*) FROM mpslab.commits");
        int blocks = count(db, "SELECT count(*) FROM mpslab.commit_blocks");
        var fork = store.createBranch(id, "edit-right", overflow.id());
        require(count(db, "SELECT count(*) FROM mpslab.commits") == commits
                        && count(db, "SELECT count(*) FROM mpslab.commit_blocks") == blocks, "Branching copied revision rows.");
        require(store.snapshot(id, fork.head()).equals(store.snapshot(id, overflow.id())), "The fork lost inherited roots.");
        require(!blockOf(db, repository, "wide-001", overflow).equals(blockOf(db, repository, "wide-100", overflow)),
                "The merge fixture should target separate blocks.");

        var leftTree = update(inserted, "wide-001", node -> rename(node, "left"));
        var rightTree = update(inserted, "wide-100", node -> rename(node, "right"));
        var left = publish(store, id, main, overflow.id(), "Edit first block", leftTree);
        var larger = resizeText(single, 512 * 1024);
        var right = store.publish(id, fork.id(), fork.head(), "Edit last block and large property", 2, List.of(put(rightTree), put(larger)));
        int payloads = count(db, "SELECT count(*) FROM mpslab.block_versions");
        var merged = store.merge(id, main, left.id(), fork.id(), right.id(), "Merge independent blocks");
        require(merged.parents().equals(List.of(left.id(), right.id())), "The merge lost its second parent.");
        require(tree(store, id, right.id(), "wide").equals(rightTree), "The source snapshot changed.");
        var combined = update(leftTree, "wide-100", node -> rename(node, "right"));
        require(tree(store, id, merged.id(), "wide").equals(combined), "The merge lost an independent block edit.");
        require(tree(store, id, merged.id(), larger.id()).equals(larger), "The merged large property did not round-trip.");
        requireInlineBlock(blockWritten(db, merged.id(), larger.id()), larger, LIMIT);
        require(count(db, "SELECT count(*) FROM mpslab.block_versions") == payloads && deltas(db, "commit_blocks", merged) == 2,
                "The merge copied an existing payload.");
        require(store.merge(id, main, merged.id(), fork.id(), right.id(), "Merge known parent").id().equals(merged.id()),
                "The second parent was not treated as an ancestor.");
        var history = store.history(id, merged.id(), 0, 250).items();
        require(history.getFirst().equals(merged) && history.getLast().id().equals(initial.head()), "The first-parent history lost a revision.");

        var competing = store.createBranch(id, "competing", merged.id());
        var mainEdit = publish(store, id, main, merged.id(), "Main property", update(combined, "wide-001", node -> rename(node, "main")));
        var conflict = publish(store, id, competing.id(), competing.head(), "Competing property",
                update(combined, "wide-001", node -> rename(node, "competing")));
        int beforeConflict = count(db, "SELECT count(*) FROM mpslab.commits");
        var failureRecording = inspector.start();
        expectConflict(() -> store.merge(id, main, mainEdit.id(), competing.id(), conflict.id(), "Conflicting block edits"));
        require(store.branch(id, main).head().equals(mainEdit.id()) && count(db, "SELECT count(*) FROM mpslab.commits") == beforeConflict
                && inspector.counts(failureRecording.id()).isEmpty(), "The failed merge left committed changes.");

        var removed = store.publish(id, main, mainEdit.id(), "Delete large root", 1, List.of(Store.Change.remove("large")));
        require(store.snapshot(id, removed.id()).size() == 3, "The deleted root remained visible.");
        requireMissingRoot(store, id, removed.id(), "large");
        var readded = node("large", 0, List.of());
        var restored = publish(store, id, main, removed.id(), "Reuse root ID", readded);
        require(tree(store, id, restored.id(), "large").equals(readded), "Restoring the ID resurrected its old blocks.");
        require(store.snapshot(id, initial.head()).equals(originals), "Historical reads lost a deleted root.");
        require(store.clear() == 1 && store.repositories().isEmpty() && inspector.recordings(0, 10).items().isEmpty()
                && count(db, "SELECT count(*) FROM mpslab.block_versions") == 0, "Clear did not reset block storage and recordings.");
        System.out.println("Verified the clean schema, inline oversized properties, payload reuse, two-parent merge, and Clear Database.");

        String legacyUrl = System.getenv("TESTBED_PG_BLOCKS_LEGACY_TEST_URL");
        if (legacyUrl != null) {
            require(!url.equals(legacyUrl), "Use a separate database for the legacy migration check.");
            checkLegacyValues(new Database(legacyUrl, user, password, true), single);
        }
    }

    private static void checkPooledTransactions(Database db) throws SQLException {
        int isolation;
        int process;
        try (var c = db.open()) {
            isolation = c.getTransactionIsolation();
            process = backendProcess(c);
        }
        require(db.read(c -> {
            require(c.isReadOnly() && c.getTransactionIsolation() == Connection.TRANSACTION_REPEATABLE_READ,
                    "Block reads should run in a repeatable-read transaction.");
            return backendProcess(c);
        }) == process, "PostgreSQL should reuse the backend connection.");
        try (var c = db.open()) {
            require(!c.isReadOnly() && c.getAutoCommit() && c.getTransactionIsolation() == isolation,
                    "Borrowing a connection after a block read should restore its default state.");
        }

        var rejected = Problem.conflict("Test failure in a PostgreSQL write transaction.");
        try {
            db.write(c -> {
                execute(c, "CREATE TEMP TABLE mps_pool_rollback_probe (id int)");
                throw rejected;
            });
            throw new AssertionError("The failing PostgreSQL write returned successfully.");
        } catch (Problem failure) {
            require(failure == rejected, "The PostgreSQL write did not report its original failure.");
        }
        db.read(c -> {
            require(backendProcess(c) == process, "A successful rollback should let the pool reuse the connection.");
            try (var query = prepare(c, "SELECT to_regclass('pg_temp.mps_pool_rollback_probe') IS NULL");
                 var row = query.executeQuery()) {
                require(row.next() && row.getBoolean(1), "The failed PostgreSQL write left a temporary table behind.");
            }
            return null;
        });
    }

    private static int backendProcess(Connection c) throws SQLException {
        try (var query = prepare(c, "SELECT pg_backend_pid()"); var row = query.executeQuery()) {
            require(row.next(), "PostgreSQL did not report its backend process.");
            return row.getInt(1);
        }
    }

    private static void checkLegacyValues(Database db, Node node) {
        UUID repo = UUID.randomUUID();
        UUID branch = UUID.randomUUID();
        UUID legacy = UUID.randomUUID();
        UUID legacyEdit = UUID.randomUUID();
        String payload = legacyBlock(node);
        String properties = JSON.toJson(node.properties(), PROPERTY_TYPE);
        String payloadHash = PostgresStore.digest(payload);
        String valueHash = PostgresStore.digest(properties);
        var oldEdit = resizeText(node, 300 * 1024);
        String updatedProperties = JSON.toJson(oldEdit.properties(), PROPERTY_TYPE);
        String updatedHash = PostgresStore.digest(updatedProperties);
        db.write(c -> {
            execute(c, "CREATE SCHEMA mpslab");
            execute(c, """
                    CREATE TABLE mpslab.schema_migrations (
                        version text PRIMARY KEY, applied_at timestamptz NOT NULL DEFAULT clock_timestamp()
                    )
                    """);
            execute(c, Database.resource("/migrations/repository_common.sql"));
            for (String migration : List.of("V001__block_repository.sql", "V002__recording.sql", "V003__append_only_recordings.sql")) {
                execute(c, Database.resource("/migrations/" + migration));
                execute(c, "INSERT INTO mpslab.schema_migrations(version) VALUES (?)", migration);
            }
            execute(c, "INSERT INTO mpslab.repositories(id,name,model_ref) VALUES (?, 'Legacy values check', 'legacy-fixture')", repo);
            execute(c, "INSERT INTO mpslab.commits(repo_id,id,message,edit_count) VALUES (?,?,?,1)", repo, legacy, "Legacy separate property values");
            execute(c, "INSERT INTO mpslab.commits(repo_id,id,parent_id,message,edit_count) VALUES (?,?,?,?,1)",
                    repo, legacyEdit, legacy, "Legacy property-only edit");
            execute(c, "INSERT INTO mpslab.branches(repo_id,id,name,head_id) VALUES (?,?, 'main', ?)", repo, branch, legacyEdit);
            execute(c, """
                    INSERT INTO mpslab.commit_roots(repo_id,commit_id,root_id,deleted,folder,label,concept)
                    VALUES (?,?,?,false,'fixtures',?,?)
                    """, repo, legacy, node.id(), node.id(), node.concept().name());
            execute(c, "INSERT INTO mpslab.block_anchors(repo_id,root_id,block_id) VALUES (?,?,?)", repo, node.id(), node.id());
            execute(c, "INSERT INTO mpslab.block_versions(repo_id,hash,payload,payload_bytes) VALUES (?,?,?::jsonb,?)",
                    repo, payloadHash, payload, BlockLayout.bytes(payload));
            execute(c, "INSERT INTO mpslab.commit_blocks(repo_id,commit_id,root_id,block_id,version_hash) VALUES (?,?,?,?,?)",
                    repo, legacy, node.id(), node.id(), payloadHash);
            execute(c, "INSERT INTO mpslab.node_values(repo_id,hash,properties) VALUES (?,?,?::jsonb)",
                    repo, valueHash, properties);
            execute(c, """
                    INSERT INTO mpslab.node_locations(repo_id,commit_id,root_id,node_id,block_id,order_key,value_hash)
                    VALUES (?,?,?,?,?,0,?)
                    """, repo, legacy, node.id(), node.id(), node.id(), valueHash);
            execute(c, "INSERT INTO mpslab.node_values(repo_id,hash,properties) VALUES (?,?,?::jsonb)", repo, updatedHash, updatedProperties);
            execute(c, """
                    INSERT INTO mpslab.node_locations(repo_id,commit_id,root_id,node_id,block_id,order_key,value_hash)
                    VALUES (?,?,?,?,?,0,?)
                    """, repo, legacyEdit, node.id(), node.id(), node.id(), updatedHash);
            return null;
        });
        db.migrate();
        require(db.legacyValues(), "The migration should retain the PostgreSQL table needed by history.");
        require(count(db, """
                SELECT count(*) FROM pg_class
                WHERE oid IN (to_regclass('mpslab.node_locations'), to_regclass('mpslab.rec_node_locations'),
                              to_regclass('mpslab.block_anchors'), to_regclass('mpslab.rec_block_anchors'))
                """) == 0, "Migration retained a retired block table.");
        var store = new PostgresStore(db, LIMIT);
        require(tree(store, repo.toString(), legacy.toString(), node.id()).equals(node), "The legacy PostgreSQL property row did not load.");
        require(tree(store, repo.toString(), legacyEdit.toString(), node.id()).equals(oldEdit), "The historic property-only edit did not load.");
        var fork = store.createBranch(repo.toString(), "legacy-fork", legacy.toString());
        var added = node("added", 0, List.of());
        var edited = publish(store, repo.toString(), fork.id(), fork.head(), "An independent root edit", added);
        var merged = store.merge(repo.toString(), fork.id(), edited.id(), branch.toString(), legacyEdit.toString(), "Merge a legacy property edit");
        require(deltas(db, "commit_blocks", merged) == 0
                        && tree(store, repo.toString(), merged.id(), node.id()).equals(oldEdit)
                        && tree(store, repo.toString(), merged.id(), added.id()).equals(added),
                "The merge did not retain the old property-only edit alongside the new root.");
        var resized = resizeText(node, 320 * 1024);
        var rewritten = publish(store, repo.toString(), fork.id(), merged.id(), "Inline legacy properties", resized);
        requireInlineBlock(blockWritten(db, rewritten.id(), node.id()), resized, LIMIT);
        require(tree(store, repo.toString(), rewritten.id(), node.id()).equals(resized)
                        && tree(store, repo.toString(), legacy.toString(), node.id()).equals(node), "Rewriting the legacy branch altered its history.");
        require(count(db, "SELECT count(*) FROM mpslab.node_values") == 2, "Rewriting legacy data should reuse its historical value rows.");
        require(store.clear() == 1, "Clear did not remove the legacy fixture repository.");
        System.out.println("Verified PostgreSQL migration keeps a property list referenced by history.");
    }

    private static Block blockWritten(Database db, String commit, String anchor) {
        return db.read(c -> {
            try (var query = prepare(c, """
                    SELECT p.payload FROM mpslab.commit_blocks b
                    JOIN mpslab.block_versions p ON p.repo_id = b.repo_id AND p.hash = b.version_hash
                    WHERE b.commit_id = ? AND b.root_id = ? AND b.block_id = ?
                    """, UUID.fromString(commit), anchor, anchor); var row = query.executeQuery()) {
                require(row.next(), "Missing block payload for " + anchor);
                return Block.parse(row.getString(1));
            }
        });
    }

    private static void execute(Connection c, String sql, Object... args) throws SQLException {
        try (var query = prepare(c, sql, args)) { query.executeUpdate(); }
    }

    private static int report(Database db, Commit commit, String label) {
        return db.read(c -> {
            var anchors = new ArrayList<String>();
            int bytes = 0;
            try (var query = prepare(c, """
                    SELECT b.block_id, p.payload_bytes FROM mpslab.commit_blocks b
                    JOIN mpslab.block_versions p ON p.repo_id = b.repo_id AND p.hash = b.version_hash
                    WHERE b.commit_id = ? ORDER BY b.root_id, b.block_id
                    """, UUID.fromString(commit.id())); var rows = query.executeQuery()) {
                while (rows.next()) {
                    anchors.add(rows.getString(1));
                    bytes += rows.getInt(2);
                }
            }
            System.out.printf("%s | %s | %d bytes%n", label, String.join(", ", anchors), bytes);
            return anchors.size();
        });
    }

    private static String blockOf(Database db, UUID repo, String node, Commit commit) {
        return db.read(c -> {
            try (var query = prepare(c, PostgresStore.ANCESTRY + """
                    , visible AS (
                        SELECT DISTINCT ON (b.block_id) b.repo_id, b.block_id, b.version_hash
                        FROM history h JOIN mpslab.commit_blocks b ON b.commit_id = h.id AND b.repo_id = ?
                        WHERE b.root_id = 'wide'
                        ORDER BY b.block_id, h.distance
                    )
                    SELECT v.block_id FROM visible v JOIN mpslab.block_versions p
                        ON p.repo_id = v.repo_id AND p.hash = v.version_hash
                    WHERE jsonb_exists(p.payload, ?)
                    """, repo, UUID.fromString(commit.id()), repo, repo, node); var row = query.executeQuery()) {
                require(row.next(), "Missing block for " + node);
                return row.getString(1);
            }
        });
    }

    private static int deltas(Database db, String table, Commit commit) {
        return count(db, "SELECT count(*) FROM mpslab." + table + " WHERE commit_id = ?", UUID.fromString(commit.id()));
    }

    private static int count(Database db, String sql, Object... args) {
        return db.read(c -> {
            try (var query = prepare(c, sql, args); var rows = query.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        });
    }
}
