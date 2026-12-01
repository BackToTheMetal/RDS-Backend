package testbed.server;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static testbed.server.Database.prepare;
import static testbed.server.DoltDatabase.*;
import static testbed.shared.Wire.*;

final class DoltStore implements Store {
    private static final String HEAD = "SELECT DOLT_HASHOF('HEAD')";
    private static final String EDITS = "\n\nMPS-Edits: ";
    private static final String LOG_COLUMNS = "commit_hash, parents, message, `date`";
    private final DoltDatabase db;
    private final DoltBlockStore blocks;

    DoltStore(DoltDatabase db, DoltBlockStore blocks) {
        this.db = db;
        this.blocks = blocks;
    }

    @Override public List<Repository> repositories() {
        return db.read(c -> rows(c, "SELECT id, name, model_ref FROM repositories AS OF 'HEAD' ORDER BY name", DoltStore::repo));
    }

    @Override public Repository repository(String repo) { return db.read(c -> repository(c, repo)); }

    private static Repository repository(Connection c, String id) throws SQLException {
        var repo = first(c, "SELECT id, name, model_ref FROM repositories AS OF 'HEAD' WHERE id = ?", DoltStore::repo, id);
        if (repo == null) throw Problem.missing("Repository was not found.");
        return repo;
    }

    @Override public List<Branch> branches(String repo) {
        return db.read(c -> {
            repository(c, repo);
            return rows(c, "SELECT name, hash FROM dolt_branches ORDER BY name",
                    r -> new Branch(r.getString(1), r.getString(1), r.getString(2)));
        });
    }

    @Override public Branch branch(String repo, String branch) {
        return db.read(c -> {
            repository(c, repo);
            var found = first(c, "SELECT name, hash FROM dolt_branches WHERE name = ?",
                    r -> new Branch(r.getString(1), r.getString(1), r.getString(2)), branch);
            if (found == null || !found.id().equals(branch)) throw Problem.missing("Branch was not found.");
            return found;
        });
    }

    @Override public Commit commit(String repo, String hash) {
        return db.read(c -> commit(c, repo, hash));
    }

    private static Commit commit(Connection c, String repo, String hash) throws SQLException {
        String base = checkedBase(c, repo, hash);
        // The requested hash has already been resolved and checked in the repository snapshot.
        return first(c, "SELECT " + LOG_COLUMNS + " FROM DOLT_LOG(?, '--parents') LIMIT 1",
                r -> commit(r, base), hash);
    }

    private static String checkedBase(Connection c, String repo, String hash) throws SQLException {
        if (hash == null || !hash.matches("[0-9a-v]{32}")) throw Problem.missing("Commit was not found.");
        try {
            String base = first(c, "SELECT base_hash FROM repositories AS OF ? WHERE id = ?", r -> r.getString(1), hash, repo);
            if (base != null) return base;
        } catch (SQLException failure) {
            // MySQL-compatible errors for an unknown revision or a commit older than the schema.
            if (!"42S02".equals(failure.getSQLState()) && !failure.getMessage().contains("commit not found")) throw failure;
        }
        throw Problem.missing("Commit was not found.");
    }

    @Override public Page<Commit> history(String repo, String head, int offset, int limit) {
        return db.read(c -> {
            String base = checkedBase(c, repo, head);
            return Page.of(rows(c, "SELECT " + LOG_COLUMNS + " FROM DOLT_LOG(?, ?, '--parents') LIMIT ? OFFSET ?",
                    r -> commit(r, base), head, "^" + base, limit + 1, offset), offset, limit);
        });
    }

    @Override public Page<RootSummary> roots(String repo, String hash, int offset, int limit) {
        return db.read(c -> {
            checkedBase(c, repo, hash);
            return Page.of(rows(c, """
                    SELECT root_id, folder, label, concept FROM roots AS OF ? WHERE repo_id = ?
                    ORDER BY folder, label, root_id LIMIT ? OFFSET ?
                    """, r -> new RootSummary(r.getString(1), r.getString(2), r.getString(3), r.getString(4)),
                    hash, repo, limit + 1, offset), offset, limit);
        });
    }

    @Override public List<Root> snapshot(String repo, String hash) {
        return db.read(c -> {
            checkedBase(c, repo, hash);
            if (blocks != null) return blocks.snapshot(c, repo, hash);
            return rows(c, "SELECT folder, tree FROM roots AS OF ? WHERE repo_id = ? ORDER BY root_id",
                    r -> new Root(r.getString(1), JSON.fromJson(r.getString(2), Node.class)), hash, repo);
        });
    }

    @Override public Root findRoot(String repo, String hash, String root) {
        return db.read(c -> {
            checkedBase(c, repo, hash);
            if (blocks != null) return blocks.findRoot(c, repo, hash, root);
            return first(c, "SELECT folder, tree FROM roots AS OF ? WHERE repo_id = ? AND root_id = ?",
                    r -> new Root(r.getString(1), JSON.fromJson(r.getString(2), Node.class)), hash, repo, root);
        });
    }

    @Override public Branch initialize(Repository repo, List<Change> roots) {
        return db.write(c -> {
            String head = first(c, HEAD, r -> r.getString(1));
            var existing = first(c, "SELECT id, name, model_ref FROM repositories AS OF 'HEAD' LIMIT 1", DoltStore::repo);
            if (existing != null) {
                if (!existing.name().equals(repo.name())) throw Problem.conflict("This Dolt experiment already has a repository.");
                return new Branch(MAIN, MAIN, head);
            }
            requireClean(c);
            return transaction(c, tx -> {
                execute(tx, "INSERT INTO repositories (id, name, model_ref, base_hash) VALUES (?, ?, ?, ?)",
                        repo.id(), repo.name(), repo.model(), head);
                writeRoots(tx, repo.id(), roots);
                db.stageChanges(tx);
                return new Branch(MAIN, MAIN, version(tx, message("Initialize Agreement project", roots.size())));
            });
        });
    }

    @Override public Branch createBranch(String repo, String name, String from) {
        if (!name.matches("[a-zA-Z0-9][a-zA-Z0-9._/-]{0,119}")) {
            throw new IllegalArgumentException("Use up to 120 letters, digits, dots, underscores, hyphens or slashes for a Dolt branch name.");
        }
        return db.write(c -> {
            checkedBase(c, repo, from);
            if (first(c, "SELECT 1 FROM dolt_branches WHERE LOWER(name) = LOWER(?)", r -> r.getInt(1), name) != null) {
                throw Problem.conflict("A branch with that name already exists.");
            }
            try {
                execute(c, "CALL DOLT_BRANCH(?, ?)", name, from);
            } catch (SQLException failure) {
                if (failure.getMessage().contains("invalid branch name")) throw new IllegalArgumentException(failure.getMessage());
                throw failure;
            }
            if (blocks == null) return new Branch(name, name, from);
            // A fork of a pre-migration commit needs the same schema as its merge peers.
            db.use(c, name);
            String migrated = db.migrateBlockBranch(c);
            return new Branch(name, name, migrated == null ? from : migrated);
        });
    }

    @Override public void deleteBranch(String repo, String branch, String expectedHead) {
        if (MAIN.equalsIgnoreCase(branch)) throw Problem.conflict("Dolt requires the main branch in this testbed.");
        db.write(c -> {
            repository(c, repo);
            expectHead(c, branch, expectedHead);
            DoltInspector.stopOnBranch(c, branch, expectedHead);
            execute(c, "CALL DOLT_BRANCH('-D', ?)", branch);
            return null;
        });
    }

    @Override public Commit publish(String repo, String branch, String expectedHead, String message, int edits, List<Change> roots) {
        return db.write(c -> {
            repository(c, repo);
            expectHead(c, branch, expectedHead);
            db.use(c, branch);
            String hash = transaction(c, tx -> {
                expectHead(tx, branch, expectedHead);
                requireClean(tx);
                boolean migrated = blocks != null && db.dropRetiredLocations(tx);
                writeRoots(tx, repo, roots);
                if (!db.stageChanges(tx) && !migrated) return expectedHead;
                return version(tx, message(message, edits));
            });
            return commit(c, repo, hash);
        });
    }

    @Override public MergeCommit mergeWithReport(String repo, String branch, String expectedHead, String source, String sourceHead, String message) {
        if (branch.equalsIgnoreCase(source)) throw new IllegalArgumentException("Choose a different source branch.");
        return db.write(c -> {
            repository(c, repo);
            expectHead(c, branch, expectedHead);
            db.use(c, branch);
            return transaction(c, tx -> {
                expectHead(tx, branch, expectedHead);
                if (!branchHead(tx, source).equals(sourceHead)) throw Problem.conflict("Source branch head changed. Refresh and retry.");
                requireClean(tx);
                return mergeCandidate(tx, repo, expectedHead, sourceHead, message);
            });
        });
    }

    private MergeCommit mergeCandidate(Connection c, String repo, String expectedHead, String sourceHead, String message) throws SQLException {
        int blocked = first(c, "CALL DOLT_MERGE(?, '--no-ff', '--no-commit')", r -> r.getInt("conflicts"), sourceHead);
        if (blocked != 0) throw rejectedMerge(c, repo, expectedHead, sourceHead, nativeConflicts(c, repo));
        if (!Boolean.TRUE.equals(first(c, "SELECT is_merging FROM dolt_merge_status", r -> r.getBoolean(1)))) {
            return new MergeCommit(commit(c, repo, expectedHead), List.of());
        }
        var conflicts = blocks == null ? rootIdentityConflicts(c, repo) : blocks.mergeConflicts(c, repo);
        if (!conflicts.isEmpty()) throw rejectedMerge(c, repo, expectedHead, sourceHead, conflicts);
        var changes = mergeRoots(c, repo, expectedHead, "WORKING");
        db.stageChanges(c);
        String hash = first(c, "CALL DOLT_COMMIT('--allow-empty', '-m', ?, '--author', ?)", r -> r.getString(1), message, AUTHOR);
        return new MergeCommit(commit(c, repo, hash), changes);
    }

    private Problem rejectedMerge(Connection c, String repo, String target, String source, List<MergeConflict> conflicts) throws SQLException {
        String base = first(c, "SELECT DOLT_MERGE_BASE(?, ?)", r -> r.getString(1), target, source);
        var incoming = mergeRoots(c, repo, base, source);
        var extra = new HashSet<String>();
        for (var conflict : conflicts) if (conflict.root() != null) extra.add(conflict.root());
        for (var change : incoming) extra.remove(change.root().id());
        var summaries = rootSummaries(c, repo, target, extra);
        return MergeReports.rejected(base, source, target, incoming, conflicts, summaries::get);
    }

    private static List<MergeConflict> nativeConflicts(Connection c, String repo) throws SQLException {
        var result = new ArrayList<MergeConflict>();
        var schema = rows(c, "SELECT table_name FROM dolt_schema_conflicts ORDER BY table_name", r -> r.getString(1));
        for (String table : schema) result.add(new MergeConflict(null, null, "Conflicting schema changes to " + table + "."));
        String tables = "SELECT `table` FROM %s ORDER BY `table`";
        for (String table : rows(c, tables.formatted("dolt_conflicts"), r -> r.getString(1))) {
            if (schema.contains(table)) continue;
            String item = switch (table) {
                case "roots" -> "root";
                case "node_blocks" -> "node block";
                case LEGACY_VALUES -> "node properties";
                default -> null;
            };
            if (item == null) {
                result.add(new MergeConflict(null, null, "Conflicting changes in Dolt table " + table + "."));
                continue;
            }
            String node = switch (table) {
                case "node_blocks" -> "COALESCE(our_block_id, their_block_id, base_block_id)";
                case LEGACY_VALUES -> "COALESCE(our_node_id, their_node_id, base_node_id)";
                default -> "NULL";
            };
            result.addAll(rows(c, "SELECT COALESCE(our_root_id, their_root_id, base_root_id), " + node + " FROM "
                            + identifier("dolt_conflicts_" + table)
                            + " WHERE COALESCE(our_repo_id, their_repo_id, base_repo_id) = ? ORDER BY 1, 2",
                    r -> new MergeConflict(r.getString(1), r.getString(2), "Dolt found conflicting changes to this " + item + "."), repo));
        }
        for (String table : rows(c, tables.formatted("dolt_constraint_violations"), r -> r.getString(1))) {
            String node = switch (table) {
                case "node_blocks" -> "block_id";
                case LEGACY_VALUES -> "node_id";
                case "roots" -> "NULL";
                default -> null;
            };
            if (node == null) {
                result.add(new MergeConflict(null, null, "Dolt found a constraint violation in " + table + "."));
            } else {
                result.addAll(rows(c, "SELECT root_id, " + node + ", violation_type FROM "
                                + identifier("dolt_constraint_violations_" + table) + " WHERE repo_id = ? ORDER BY 1, 2",
                        r -> new MergeConflict(r.getString(1), r.getString(2), "Dolt found a " + r.getString(3) + " constraint violation."), repo));
            }
        }
        if (result.isEmpty()) result.add(new MergeConflict(null, null, "Dolt found conflicting changes."));
        return result;
    }

    private List<MergeRootChange> mergeRoots(Connection c, String repo, String before, String after) throws SQLException {
        var changes = new LinkedHashMap<String, MergeRootChange>();
        for (var row : rows(c, """
                SELECT from_root_id, from_folder, from_label, from_concept, to_root_id, to_folder, to_label, to_concept
                FROM DOLT_DIFF(?, ?, 'roots') WHERE COALESCE(to_repo_id, from_repo_id) = ?
                """, r -> MergeReports.change(summary(r, 1), summary(r, 5)), before, after, repo)) {
            changes.put(row.root().id(), row);
        }
        if (blocks != null) {
            var changedBlocks = new HashSet<>(diffRootIds(c, repo, before, after, "node_blocks"));
            if (legacyValues(c, before) || legacyValues(c, "WORKING".equals(after) ? null : after)) {
                changedBlocks.addAll(diffRootIds(c, repo, before, after, LEGACY_VALUES));
            }
            changedBlocks.removeAll(changes.keySet());
            for (var root : rootSummaries(c, repo, after, changedBlocks).values()) {
                changes.put(root.id(), MergeReports.change(root, root));
            }
        }
        return MergeReports.ordered(changes.values());
    }

    private static List<String> diffRootIds(Connection c, String repo, String before, String after, String table) throws SQLException {
        return rows(c, """
                SELECT DISTINCT COALESCE(to_root_id, from_root_id) FROM DOLT_DIFF(?, ?, ?)
                WHERE COALESCE(to_repo_id, from_repo_id) = ?
                """, r -> r.getString(1), before, after, table, repo);
    }

    private static Map<String, RootSummary> rootSummaries(Connection c, String repo, String revision, Set<String> ids) throws SQLException {
        var result = new HashMap<String, RootSummary>();
        var roots = new ArrayList<>(ids);
        for (int start = 0; start < roots.size(); start += 512) {
            boolean working = "WORKING".equals(revision);
            var args = new ArrayList<>();
            if (!working) args.add(revision);
            args.add(repo);
            var batch = roots.subList(start, Math.min(start + 512, roots.size()));
            args.addAll(batch);
            String parameters = String.join(",", Collections.nCopies(batch.size(), "?"));
            for (var summary : rows(c, "SELECT root_id, folder, label, concept FROM roots"
                    + (working ? "" : " AS OF ?") + " WHERE repo_id = ? AND root_id IN (" + parameters + ")",
                    r -> summary(r, 1), args.toArray())) result.put(summary.id(), summary);
        }
        return result;
    }

    private static RootSummary summary(ResultSet rows, int start) throws SQLException {
        String id = rows.getString(start);
        return id == null ? null : new RootSummary(id, rows.getString(start + 1), rows.getString(start + 2), rows.getString(start + 3));
    }

    private static List<MergeConflict> rootIdentityConflicts(Connection c, String repo) throws SQLException {
        var conflicts = new ArrayList<MergeConflict>();
        var nodes = new HashMap<String, String>();
        try (var select = prepare(c, "SELECT root_id, tree FROM roots WHERE repo_id = ? ORDER BY root_id", repo);
             var rows = select.executeQuery()) {
            while (rows.next()) {
                MergeReports.checkTree(rows.getString(1), JSON.fromJson(rows.getString(2), Node.class), nodes, conflicts);
            }
        }
        return conflicts;
    }

    private static void expectHead(Connection c, String branch, String expected) throws SQLException {
        if (!branchHead(c, branch).equals(expected)) throw Problem.conflict("Branch head changed. Refresh and retry.");
    }

    private void writeRoots(Connection c, String repo, List<Change> roots) throws SQLException {
        if (blocks != null) {
            blocks.writeRoots(c, repo, roots);
            return;
        }
        try (var remove = prepare(c, "DELETE FROM roots WHERE repo_id = ? AND root_id = ?");
             var put = prepare(c, """
                     INSERT INTO roots (repo_id, root_id, folder, label, concept, tree) VALUES (?, ?, ?, ?, ?, ?)
                     ON DUPLICATE KEY UPDATE folder = VALUES(folder), label = VALUES(label), concept = VALUES(concept), tree = VALUES(tree)
                     """)) {
            for (Change change : roots) {
                if (change.summary() == null) {
                    remove.setString(1, repo);
                    remove.setString(2, change.id());
                    remove.addBatch();
                } else {
                    var root = change.summary();
                    put.setString(1, repo);
                    put.setString(2, root.id());
                    put.setString(3, root.folder());
                    put.setString(4, root.label());
                    put.setString(5, root.concept());
                    put.setString(6, JSON.toJson(change.tree()));
                    put.addBatch();
                }
            }
            remove.executeBatch();
            put.executeBatch();
        }
    }

    private static String message(String text, int edits) { return text + EDITS + edits; }

    private static Commit commit(ResultSet r, String base) throws SQLException {
        String raw = r.getString(3);
        int edits = 0;
        int trailer = raw.lastIndexOf(EDITS);
        if (trailer >= 0) {
            String count = raw.substring(trailer + EDITS.length());
            if (count.matches("[0-9]{1,9}")) {
                edits = Integer.parseInt(count);
                raw = raw.substring(0, trailer);
            }
        }
        List<String> parents = Arrays.stream(r.getString(2).split(",\\s*"))
                .filter(parent -> !parent.isBlank() && !base.equals(parent)).toList();
        return new Commit(r.getString(1), parents.isEmpty() ? null : parents.getFirst(), raw,
                r.getTimestamp(4).toInstant().toString(), edits, parents);
    }

    private static Repository repo(ResultSet r) throws SQLException {
        return new Repository(r.getString(1), r.getString(2), r.getString(3));
    }

    @Override public void recordEdits(String repo, String branch, String head, Batch batch, List<Edit> applied) {
        db.write(c -> {
            try {
                execute(c, """
                        INSERT INTO working_copy_edit_log
                            (repo_id, branch_id, base_head, epoch, batch_id, base_revision, submitted_edits, applied_edits)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                        """, repo, branch, head, batch.epoch(), UUID.fromString(batch.id()).toString(), batch.revision(),
                        JSON.toJson(batch.edits()), JSON.toJson(applied));
            } catch (SQLException failure) {
                if (failure.getErrorCode() == 1062) throw Problem.conflict("This batch ID was already recorded.");
                throw failure;
            }
            return null;
        });
    }

    @Override public int clear() { return db.clear(); }
}
