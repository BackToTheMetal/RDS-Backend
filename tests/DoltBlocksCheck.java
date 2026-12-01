package testbed.server;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static testbed.server.BlockLayout.Block;
import static testbed.server.BlockLayout.PROPERTY_TYPE;
import static testbed.server.BlockLayout.bytes;
import static testbed.server.BlockFixtures.*;
import static testbed.server.DoltDatabase.*;
import static testbed.shared.Wire.*;

public final class DoltBlocksCheck {
    private static final int LIMIT = 32 * 1024;
    private record Write(String id, String operation, int bytes) {}

    public static void main(String[] args) throws SQLException {
        if (args.length != 1 || !args[0].matches("mps_blocks_check_[0-9]+")) {
            throw new IllegalArgumentException("Use a dedicated mps_blocks_check_<number> database.");
        }
        String url = env("TESTBED_DOLT_URL", "jdbc:mysql://127.0.0.1:3307/?sslMode=DISABLED&connectTimeout=5000&connectionTimeZone=UTC");
        String user = env("TESTBED_DOLT_USER", "root");
        String password = env("TESTBED_DOLT_PASSWORD", "");
        var db = new DoltDatabase(url, user, password, args[0], true);
        db.migrate();
        try (var observer = DriverManager.getConnection(url, user, password)) {
            checkPooledLocks(db, observer, args[0]);
        }
        var store = new DoltStore(db, new DoltBlockStore(LIMIT));
        var inspector = new DoltInspector(db);
        var repo = new Repository(UUID.randomUUID().toString(), "Dolt Blocks verification", "synthetic-model");
        require(store.repositories().isEmpty(), "Use an empty verification database.");
        checkOversizedChild(LIMIT);
        String id = repo.id();
        var single = node("single", 256 * 1024, List.of());
        var fixtures = List.of(wide(), large(), deep(1), single);
        var initial = store.initialize(repo, fixtures.stream().map(BlockFixtures::put).toList());
        var originals = store.snapshot(id, initial.head());
        require(originals.size() == fixtures.size(), "The fixture roots did not load.");
        for (var root : fixtures) require(root.equals(tree(store, id, initial.head(), root.id())), "The fixture did not round-trip: " + root.id());
        db.read(c -> {
            var all = rows(c, "SELECT block_id, payload FROM node_blocks WHERE repo_id = ?", r -> Block.parse(r.getString(2)), id);
            var oversized = all.stream().filter(block -> bytes(block.json()) > LIMIT).toList();
            require(oversized.size() == 1, "Only the large node should exceed the target in these fixtures.");
            requireInlineBlock(oversized.getFirst(), single, LIMIT);
            require(!legacyValues(c, null), "The current schema should omit the legacy property table.");
            require(!hasLocations(c, initial.head()), "The current schema should omit node_locations.");
            require(blockCount(c, id, "wide") > 1 && blockCount(c, id, "deep-1") > 1, "The stress fixtures did not span blocks.");
            var large = rows(c, "SELECT payload FROM node_blocks WHERE repo_id = ? AND root_id = 'large'",
                    r -> Block.parse(r.getString(1)), id);
            for (int section = 1; section <= 3; section++) {
                for (int folder = 1; folder <= 3; folder++) {
                    String anchor = "section-" + section + "-folder-" + folder;
                    long groups = large.stream().filter(block -> block.nodes().containsKey(anchor)
                            || block.nodes().values().stream().anyMatch(node -> anchor.equals(node.parent()))).count();
                    require(groups == 1, "A fitting child subtree crossed a block boundary.");
                }
            }
            return null;
        });
        System.out.println("Reconstructed a 100-child root, nine intact child subtrees, a 40-level chain, and one oversized node.");

        var session = inspector.start(MAIN);
        Node property = update(wide(), "wide-100", node -> rename(node, "wide changed"));
        var changed = publish(store, id, MAIN, initial.head(), "Property edit", property);
        var propertyWrites = report(db, initial.head(), changed.id(), "Property edit");
        require(propertyWrites.size() == 1, "The property edit should rewrite one block.");
        require(tree(store, id, changed.id(), property.id()).equals(property), "The property edit did not round-trip.");

        var earlyChildren = new ArrayList<>(property.children());
        earlyChildren.addFirst(child(node("wide-inserted", 850, List.of())));
        Node inserted = children(property, earlyChildren);
        var insertion = publish(store, id, MAIN, changed.id(), "Early sibling insertion", inserted);
        var insertionWrites = report(db, changed.id(), insertion.id(), "Early sibling insertion");
        require(tree(store, id, insertion.id(), inserted.id()).equals(inserted), "The insert lost sibling ordering.");
        require(insertionWrites.size() < db.read(c -> blockCount(c, id, "wide")), "The insert rewrote every block.");

        Node moved = movedSubtree();
        var movement = publish(store, id, MAIN, insertion.id(), "Subtree move", moved);
        report(db, insertion.id(), movement.id(), "Subtree move");
        require(tree(store, id, movement.id(), moved.id()).equals(moved), "The subtree move changed containment or order.");
        require(store.snapshot(id, initial.head()).equals(originals), "The original native snapshot changed.");

        inspector.stop(session.id());
        var overlay = inspector.recordingRows(session.id(), "node_blocks", null, null, null, 0, 250).items();
        require(overlay.stream().anyMatch(row -> row.change() == null) && overlay.stream().anyMatch(row -> row.change() != null),
                "The inspector should show recorded block changes alongside untouched blocks.");
        require(inspector.tables().stream().noneMatch(table -> table.name().equals("node_locations")),
                "The inspector lists the retired table.");
        require(inspector.tables().stream().anyMatch(table -> table.name().equals("node_blocks")
                && table.foreignKeys().stream().anyMatch(key -> key.targetTable().equals("roots"))),
                "Blocks should still link to their root.");

        var leftNode = "wide-001";
        var rightNode = "wide-100";
        db.read(c -> {
            require(!blockOf(c, id, leftNode).equals(blockOf(c, id, rightNode)), "The merge edits must target separate blocks.");
            return null;
        });
        var right = store.createBranch(id, "edit-right", movement.id());
        var leftEdit = update(inserted, leftNode, node -> rename(node, "left"));
        var rightEdit = update(inserted, rightNode, node -> rename(node, "right"));
        var left = publish(store, id, MAIN, movement.id(), "Edit first block", leftEdit);
        var larger = resizeText(single, 384 * 1024);
        var rightCommit = store.publish(id, right.id(), right.head(), "Edit last block and large property", 2, List.of(put(rightEdit), put(larger)));
        var merged = store.merge(id, MAIN, left.id(), right.id(), rightCommit.id(), "Merge independent blocks");
        require(merged.parents().equals(List.of(left.id(), rightCommit.id())), "The merge did not retain native parents.");
        Node combined = update(leftEdit, rightNode, node -> rename(node, "right"));
        require(tree(store, id, merged.id(), combined.id()).equals(combined), "The merge lost an independent block edit.");
        require(tree(store, id, merged.id(), larger.id()).equals(larger), "The merged large property did not round-trip.");
        var largeWrite = report(db, left.id(), merged.id(), "Merge larger property");
        require(largeWrite.stream().anyMatch(write -> write.id().equals(larger.id()) && write.bytes() > 384 * 1024),
                "The merge should store the entire large value in the block.");

        var competing = store.createBranch(id, "competing", merged.id());
        var mainEdit = publish(store, id, MAIN, merged.id(), "Main property", update(combined, leftNode, node -> rename(node, "main wins")));
        var conflict = publish(store, id, competing.id(), competing.head(), "Competing property",
                update(combined, leftNode, node -> rename(node, "different value")));
        expectConflict(() -> store.merge(id, MAIN, mainEdit.id(), competing.id(), conflict.id(), "Conflicting block edits"));
        require(store.branch(id, MAIN).head().equals(mainEdit.id()), "The conflict changed the target head.");

        // Dolt can merge valid JSON that describes a disconnected tree.
        var invalid = store.createBranch(id, "invalid-tree", mainEdit.id());
        String invalidHead = db.write(c -> {
            db.use(c, invalid.id());
            return transaction(c, tx -> {
                execute(tx, """
                        UPDATE node_blocks SET payload = JSON_SET(payload, ?, 'missing-parent')
                        WHERE repo_id = ? AND root_id = 'wide' AND block_id = ?
                        """, "$.\"" + leftNode + "\".parent", id, blockOf(tx, id, leftNode));
                db.stageChanges(tx);
                return version(tx, "Disconnected block payload");
            });
        });
        expectConflict(() -> store.merge(id, MAIN, mainEdit.id(), invalid.id(), invalidHead, "Reject inconsistent merge"));
        require(store.branch(id, MAIN).head().equals(mainEdit.id()), "Tree validation changed the target head.");
        db.read(c -> { requireClean(c); return null; });

        var removed = store.publish(id, MAIN, mainEdit.id(), "Delete oversized root", 1, List.of(Store.Change.remove("single")));
        require(store.snapshot(id, removed.id()).size() == 3, "Deleting the root left its block or values behind.");
        requireMissingRoot(store, id, removed.id(), "single");
        require(store.snapshot(id, initial.head()).equals(originals), "Historical reads lost a deleted root.");
        checkSchemaRemoval(db, store, id, removed.id());
        checkLegacyValues(db, store, id, initial.head(), single);
        require(store.clear() == 1 && store.repositories().isEmpty() && inspector.recordings(0, 10).items().isEmpty(),
                "Clear did not reset the dedicated block database and recordings.");
        require(inspector.tables().stream().noneMatch(table -> table.name().equals(LEGACY_VALUES)), "Clear restored the obsolete table.");
        System.out.println("Verified schema removal, inline oversized properties, legacy history, native merge, and Clear Database.");
    }

    private static void checkPooledLocks(DoltDatabase db, Connection observer, String name) throws SQLException {
        String lockName = "mps_testbed_" + name;
        long session = db.write(c -> first(c, "SELECT CONNECTION_ID()", r -> r.getLong(1)));
        long reused = db.read(c -> first(c, "SELECT CONNECTION_ID()", r -> r.getLong(1)));
        require(session == reused, "A successful Dolt operation should reuse its SQL session.");
        requireLockAvailable(observer, lockName);

        var rejected = Problem.conflict("Test failure in a Dolt write transaction.");
        try {
            db.write(c -> {
                execute(c, "START TRANSACTION");
                throw rejected;
            });
            throw new AssertionError("The failing Dolt write returned successfully.");
        } catch (Problem failure) {
            require(failure == rejected, "The Dolt write did not report its original failure.");
        }
        requireLockAvailable(observer, lockName);
        require(db.read(c -> first(c, "SELECT CONNECTION_ID()", r -> r.getLong(1))) != session,
                "A failed Dolt write should discard its SQL session.");
    }

    private static void requireLockAvailable(Connection observer, String name) throws SQLException {
        require(Integer.valueOf(1).equals(first(observer, "SELECT GET_LOCK(?, 2)", r -> r.getInt(1), name)),
                "The pooled Dolt session retained its write lock.");
        require(Integer.valueOf(1).equals(first(observer, "SELECT RELEASE_LOCK(?)", r -> r.getInt(1), name)),
                "The lock observer could not release its lock.");
    }

    private static void checkSchemaRemoval(DoltDatabase db, DoltStore store, String repo, String head) {
        var original = store.snapshot(repo, head);
        String legacy = db.write(c -> transaction(c, tx -> {
            createLegacyTable(tx, false);
            db.stageChanges(tx);
            return version(tx, "Empty legacy property table");
        }));
        db.migrate();
        var migrated = store.commit(repo, store.branch(repo, MAIN).head());
        require(migrated.parents().equals(List.of(legacy)), "The schema change should preserve the previous Dolt revision.");
        db.read(c -> {
            require(!legacyValues(c, null) && legacyValues(c, legacy), "The current table and historical schemas differ from the migration.");
            return null;
        });
        require(store.snapshot(repo, migrated.id()).equals(original) && store.snapshot(repo, legacy).equals(original),
                "Removing the empty table changed a root snapshot.");
    }

    private static void checkLegacyValues(DoltDatabase db, DoltStore store, String repo, String initial, Node node) {
        var branch = store.createBranch(repo, "legacy-values", initial);
        String legacy = db.write(c -> {
            db.use(c, branch.id());
            return transaction(c, tx -> {
                execute(tx, """
                        CREATE TABLE node_locations (
                            repo_id CHAR(36) NOT NULL,
                            root_id VARCHAR(255) NOT NULL,
                            node_id VARCHAR(255) NOT NULL,
                            block_id VARCHAR(255) NOT NULL,
                            parent_id VARCHAR(255),
                            order_key BIGINT NOT NULL,
                            PRIMARY KEY (repo_id, root_id, node_id),
                            FOREIGN KEY (repo_id, root_id, block_id)
                                REFERENCES node_blocks (repo_id, root_id, block_id) ON DELETE CASCADE
                        ) COLLATE utf8mb4_bin
                        """);
                createLegacyTable(tx, true);
                execute(tx, "UPDATE node_blocks SET payload = ? WHERE repo_id = ? AND root_id = ? AND block_id = ?",
                        legacyBlock(node), repo, node.id(), node.id());
                execute(tx, "INSERT INTO node_locations VALUES (?, ?, ?, ?, NULL, 0)", repo, node.id(), node.id(), node.id());
                execute(tx, "INSERT INTO node_values (repo_id,root_id,node_id,properties) VALUES (?,?,?,?)",
                        repo, node.id(), node.id(), JSON.toJson(node.properties(), PROPERTY_TYPE));
                execute(tx, "CALL DOLT_ADD('-A')");
                return version(tx, "Legacy separate property values");
            });
        });
        require(tree(store, repo, legacy, node.id()).equals(node), "The legacy Dolt property row did not load.");
        var peerValue = resizeText(node, 280 * 1024);
        String peer = "legacy-peer";
        String peerHead = db.write(c -> {
            execute(c, "CALL DOLT_BRANCH(?, ?)", peer, legacy);
            db.use(c, peer);
            return transaction(c, tx -> {
                execute(tx, "INSERT INTO node_locations VALUES (?, 'wide', 'wide', 'wide', NULL, 0)", repo);
                execute(tx, "UPDATE node_values SET properties = ? WHERE repo_id = ? AND root_id = ?",
                        JSON.toJson(peerValue.properties(), PROPERTY_TYPE), repo, node.id());
                execute(tx, "CALL DOLT_ADD('-A')");
                return version(tx, "Legacy edit with different property and index rows");
            });
        });
        db.migrate();
        var migrated = store.branch(repo, branch.id());
        var migratedPeer = store.branch(repo, peer);
        var historicalFork = store.createBranch(repo, "legacy-fork", legacy);
        require(store.commit(repo, migrated.head()).parents().equals(List.of(legacy))
                        && store.commit(repo, migratedPeer.head()).parents().equals(List.of(peerHead))
                        && store.commit(repo, historicalFork.head()).parents().equals(List.of(legacy)),
                "Upgrading a Dolt branch should keep its old head as a parent.");
        db.read(c -> {
            require(hasLocations(c, legacy) && hasLocations(c, peerHead), "Old native schemas were rewritten.");
            for (var ref : List.of(migrated, migratedPeer, historicalFork)) {
                require(!hasLocations(c, ref.head()), "A branch still has the retired table.");
            }
            return null;
        });
        require(store.snapshot(repo, migrated.head()).equals(store.snapshot(repo, historicalFork.head()))
                        && tree(store, repo, migratedPeer.head(), node.id()).equals(peerValue),
                "Migration altered an existing or forked snapshot.");
        var wideEdit = update(wide(), "wide-001", child -> rename(child, "edit after migration"));
        var edited = publish(store, repo, historicalFork.id(), historicalFork.head(), "Edit the historical fork", wideEdit);
        var merged = store.merge(repo, historicalFork.id(), edited.id(), peer, migratedPeer.head(), "Merge migrated histories");
        require(merged.parents().equals(List.of(edited.id(), migratedPeer.head()))
                        && tree(store, repo, merged.id(), node.id()).equals(peerValue)
                        && tree(store, repo, merged.id(), wideEdit.id()).equals(wideEdit),
                "The migrated histories lost one of the merged changes.");
        var resized = resizeText(node, 320 * 1024);
        var rewritten = publish(store, repo, branch.id(), migrated.head(), "Inline legacy properties", resized);
        var block = db.read(c -> first(c, """
                SELECT payload FROM node_blocks AS OF ? WHERE repo_id = ? AND root_id = ? AND block_id = ?
                """, r -> Block.parse(r.getString(1)), rewritten.id(), repo, node.id(), node.id()));
        requireInlineBlock(block, resized, LIMIT);
        require(tree(store, repo, rewritten.id(), node.id()).equals(resized)
                        && tree(store, repo, legacy, node.id()).equals(node), "Rewriting the legacy branch altered its history.");
        var deleted = store.publish(repo, peer, migratedPeer.head(), "Delete a root with detached properties", 1,
                List.of(Store.Change.remove(node.id())));
        db.read(c -> {
            require(first(c, "SELECT COUNT(*) FROM node_values AS OF ? WHERE root_id = ?",
                            r -> r.getInt(1), deleted.id(), node.id()) == 0,
                    "Deleting a legacy root left detached property rows behind.");
            return null;
        });
        String head = db.write(c -> transaction(c, tx -> {
            createLegacyTable(tx, false);
            db.stageChanges(tx);
            return version(tx, "Empty legacy table on main");
        }));
        db.migrate();
        require(store.branch(repo, MAIN).head().equals(head) && db.read(c -> legacyValues(c, null)),
                "The migration should retain the legacy schema while older branches use it.");
    }

    private static boolean hasLocations(java.sql.Connection c, String rev) throws java.sql.SQLException {
        return rows(c, "SHOW TABLES AS OF ?", r -> r.getString(1), rev).contains("node_locations");
    }

    private static void createLegacyTable(java.sql.Connection c, boolean oldForeignKey) throws java.sql.SQLException {
        execute(c, """
                CREATE TABLE node_values (
                    repo_id CHAR(36) NOT NULL,
                    root_id VARCHAR(255) NOT NULL,
                    node_id VARCHAR(255) NOT NULL,
                    properties JSON NOT NULL,
                    PRIMARY KEY (repo_id, root_id, node_id),
                    %s ON DELETE CASCADE
                ) COLLATE utf8mb4_bin
                """.formatted(oldForeignKey
                ? "FOREIGN KEY (repo_id, root_id, node_id) REFERENCES node_locations (repo_id, root_id, node_id)"
                : "FOREIGN KEY (repo_id, root_id) REFERENCES roots (repo_id, root_id)"));
    }

    private static List<Write> report(DoltDatabase db, String before, String after, String label) {
        var writes = db.read(c -> rows(c, """
                SELECT to_block_id, to_payload, diff_type FROM DOLT_DIFF(?, ?, 'node_blocks')
                WHERE diff_type <> 'removed' ORDER BY to_root_id, to_block_id
                """, r -> new Write(r.getString(1), r.getString(3), bytes(Block.parse(r.getString(2)).json())), before, after));
        require(!writes.isEmpty(), "Expected block writes for " + label + ".");
        System.out.printf("%s | %s | %d bytes%n", label,
                String.join(", ", writes.stream().map(row -> row.id() + " (" + row.operation() + ")").toList()),
                writes.stream().mapToInt(Write::bytes).sum());
        return writes;
    }

    private static int blockCount(java.sql.Connection c, String repo, String root) throws java.sql.SQLException {
        return first(c, "SELECT COUNT(*) FROM node_blocks WHERE repo_id = ? AND root_id = ?", r -> r.getInt(1), repo, root);
    }

    private static String blockOf(java.sql.Connection c, String repo, String node) throws java.sql.SQLException {
        var blocks = rows(c, "SELECT block_id, payload FROM node_blocks WHERE repo_id = ? AND root_id = 'wide'",
                r -> Map.entry(r.getString(1), Block.parse(r.getString(2))), repo);
        return blocks.stream().filter(block -> block.getValue().nodes().containsKey(node))
                .findFirst().orElseThrow().getKey();
    }

    private static String env(String key, String fallback) { return System.getenv().getOrDefault(key, fallback); }
}
