package testbed.server;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static testbed.server.Database.prepare;
import static testbed.server.MergeReports.*;
import static testbed.shared.Wire.*;

final class PostgresStore implements Store {
    // A merge stores its snapshot changes relative to its first parent.
    static final String ANCESTRY = """
            WITH RECURSIVE history(id, previous, distance) AS (
                SELECT id, parent_id, 0 AS distance
                FROM mpslab.commits WHERE repo_id = ? AND id = ?
                UNION ALL
                SELECT c.id, c.parent_id, h.distance + 1
                FROM history h JOIN mpslab.commits c ON c.id = h.previous AND c.repo_id = ?
            )
            """;
    static final String ROOT_PAGE = """
            SELECT page.root_id, page.folder, page.label, page.concept
            FROM mpslab.commit_root_catalogs link
            LEFT JOIN LATERAL (
                SELECT root_id, folder, label, concept, sort_position
                FROM mpslab.root_catalog_entries
                WHERE repo_id = link.repo_id AND catalog_id = link.catalog_id AND sort_position > ?
                ORDER BY sort_position LIMIT ?
            ) page ON true
            WHERE link.repo_id = ? AND link.commit_id = ?
            ORDER BY page.sort_position
            """;
    private static final String VISIBLE_ROOTS = ANCESTRY + """
            , visible AS (
                SELECT DISTINCT ON (r.root_id) r.root_id, r.version_hash, r.folder, r.label, r.concept
                FROM history h JOIN mpslab.commit_roots r ON r.commit_id = h.id AND r.repo_id = ?
                ORDER BY r.root_id, h.distance
            )
            """;
    private static final String ROOT_TREE = ANCESTRY + """
            SELECT visible.folder, version.tree
            FROM (
                SELECT r.version_hash, r.folder
                FROM history h JOIN mpslab.commit_roots r ON r.commit_id = h.id AND r.repo_id = ?
                WHERE r.root_id = ? ORDER BY h.distance LIMIT 1
            ) visible
            JOIN mpslab.root_versions version ON version.repo_id = ? AND version.hash = visible.version_hash
            """;
    private static final String MERGE_BASE = """
            WITH RECURSIVE lineage(side, id) AS (
                VALUES (0, ?::uuid), (1, ?::uuid)
                UNION
                SELECT h.side, p.id FROM lineage h
                JOIN mpslab.commits c ON c.repo_id = ? AND c.id = h.id
                CROSS JOIN LATERAL (VALUES (c.parent_id), (c.merge_parent_id)) p(id)
                WHERE p.id IS NOT NULL
            ), shared AS (
                SELECT id FROM lineage GROUP BY id HAVING count(*) = 2
            )
            SELECT id FROM shared
            EXCEPT
            SELECT p.id FROM shared s JOIN mpslab.commits c ON c.repo_id = ? AND c.id = s.id
            CROSS JOIN LATERAL (VALUES (c.parent_id), (c.merge_parent_id)) p(id)
            LIMIT 2
            """;
    private static final String COMMIT_COLUMNS = "id,parent_id,message,created_at,edit_count,merge_parent_id";
    private static final String ROOT_MEMBERSHIP = """
            INSERT INTO mpslab.commit_roots(repo_id,commit_id,root_id,version_hash,folder,label,concept) VALUES (?,?,?,?,?,?,?)
            """;
    private record WholeRoot(RootSummary summary, String hash) {}

    private final Database db;
    private final PostgresBlockStore blocks;
    PostgresStore(Database db, int byteLimit) {
        this.db = db;
        this.blocks = db.blocks() ? new PostgresBlockStore(byteLimit, db.legacyValues()) : null;
    }

    @Override
    public List<Repository> repositories() {
        return db.read(c -> {
            try (var query = prepare(c, "SELECT id, name, model_ref FROM mpslab.repositories ORDER BY name");
                 var rows = query.executeQuery()) {
                List<Repository> result = new ArrayList<>();
                while (rows.next()) result.add(repository(rows));
                return result;
            }
        });
    }

    @Override
    public List<Branch> branches(String repo) {
        return db.read(c -> {
            repository(c, repo);
            try (var query = prepare(c, "SELECT id, name, head_id FROM mpslab.branches WHERE repo_id = ? ORDER BY name", uuid(repo));
                 var rows = query.executeQuery()) {
                List<Branch> result = new ArrayList<>();
                while (rows.next()) result.add(branch(rows));
                return result;
            }
        });
    }

    @Override public Repository repository(String repo) { return db.read(c -> repository(c, repo)); }

    private Repository repository(Connection c, String repo) throws SQLException {
        try (var query = prepare(c, "SELECT id, name, model_ref FROM mpslab.repositories WHERE id = ?", uuid(repo));
             var row = query.executeQuery()) {
            if (!row.next()) throw Problem.missing("Repository was not found.");
            return repository(row);
        }
    }

    @Override public Branch branch(String repo, String branch) { return db.read(c -> branch(c, repo, branch, false)); }

    @Override public String canonicalBranchId(String branch) { return uuid(branch).toString(); }

    private Branch branch(Connection c, String repo, String branch, boolean lock) throws SQLException {
        try (var query = prepare(c, "SELECT id, name, head_id FROM mpslab.branches WHERE repo_id = ? AND id = ?" + (lock ? " FOR UPDATE" : ""),
                uuid(repo), uuid(branch)); var row = query.executeQuery()) {
            if (!row.next()) throw Problem.missing("Branch was not found.");
            return branch(row);
        }
    }

    @Override public Commit commit(String repo, String commit) { return db.read(c -> commit(c, repo, commit)); }

    private Commit commit(Connection c, String repo, String id) throws SQLException {
        try (var query = prepare(c, "SELECT " + COMMIT_COLUMNS + " FROM mpslab.commits WHERE repo_id = ? AND id = ?",
                uuid(repo), uuid(id)); var row = query.executeQuery()) {
            if (!row.next()) throw Problem.missing("Commit was not found.");
            return commit(row);
        }
    }

    @Override
    public Page<Commit> history(String repo, String head, int offset, int limit) {
        return db.read(c -> {
            String sql = ANCESTRY + "SELECT " + COMMIT_COLUMNS + " FROM mpslab.commits JOIN history USING (id)"
                    + " WHERE repo_id = ? ORDER BY distance LIMIT ? OFFSET ?";
            try (var query = prepare(c, sql, uuid(repo), uuid(head), uuid(repo), uuid(repo), limit + 1, offset);
                 var rows = query.executeQuery()) {
                List<Commit> items = new ArrayList<>();
                while (rows.next()) items.add(commit(rows));
                return Page.of(items, offset, limit);
            }
        });
    }

    @Override
    public Page<RootSummary> roots(String repo, String commit, int offset, int limit) {
        return db.read(c -> {
            try (var query = prepare(c, ROOT_PAGE, offset, limit + 1, uuid(repo), uuid(commit)); var rows = query.executeQuery()) {
                if (!rows.next()) throw Problem.missing("Commit was not found.");
                List<RootSummary> items = new ArrayList<>();
                do {
                    String id = rows.getString(1);
                    if (id != null) items.add(new RootSummary(id, rows.getString(2), rows.getString(3), rows.getString(4)));
                } while (rows.next());
                return Page.of(items, offset, limit);
            }
        });
    }

    @Override
    public Root findRoot(String repo, String commit, String root) {
        return db.read(c -> {
            commit(c, repo, commit);
            UUID repository = uuid(repo);
            if (blocks != null) return blocks.findRoot(c, repository, uuid(commit), root);
            try (var query = prepare(c, ROOT_TREE, repository, uuid(commit), repository, repository, root, repository);
                 var row = query.executeQuery()) {
                return row.next() ? new Root(row.getString(1), JSON.fromJson(row.getString(2), Node.class)) : null;
            }
        });
    }

    @Override
    public List<Root> snapshot(String repo, String commit) {
        return db.read(c -> {
            commit(c, repo, commit);
            if (blocks != null) return blocks.snapshot(c, uuid(repo), uuid(commit));
            try (var query = prepare(c, VISIBLE_ROOTS + """
                    SELECT v.folder, p.tree FROM visible v JOIN mpslab.root_versions p ON p.repo_id = ? AND p.hash = v.version_hash
                    ORDER BY v.root_id
                    """, uuid(repo), uuid(commit), uuid(repo), uuid(repo), uuid(repo))) {
                query.setFetchSize(128);
                try (var rows = query.executeQuery()) {
                    List<Root> roots = new ArrayList<>();
                    while (rows.next()) roots.add(new Root(rows.getString(1), JSON.fromJson(rows.getString(2), Node.class)));
                    return roots;
                }
            }
        });
    }

    @Override
    public Branch initialize(Repository repo, List<Change> roots) {
        return db.writeRepository(c -> {
            try (var insert = prepare(c, "INSERT INTO mpslab.repositories(id, name, model_ref) VALUES (?, ?, ?) ON CONFLICT (name) DO NOTHING",
                    uuid(repo.id()), repo.name(), repo.model())) {
                if (insert.executeUpdate() == 1) {
                    Commit initial = insertCommit(c, repo.id(), null, "Initialize Agreement project", roots.size(), roots);
                    return insertBranch(c, repo.id(), "main", initial.id());
                }
            }
            String existing;
            try (var query = prepare(c, "SELECT id FROM mpslab.repositories WHERE name = ? FOR UPDATE", repo.name());
                 var row = query.executeQuery()) {
                if (!row.next()) throw Problem.conflict("The project was reset. Run setup again.");
                existing = row.getString(1);
            }
            try (var query = prepare(c, "SELECT id, name, head_id FROM mpslab.branches WHERE repo_id = ? AND name = 'main'",
                    uuid(existing)); var row = query.executeQuery()) {
                if (row.next()) return branch(row);
            }
            try (var query = prepare(c, "SELECT id FROM mpslab.commits WHERE repo_id = ? AND parent_id IS NULL ORDER BY created_at LIMIT 1",
                    uuid(existing)); var row = query.executeQuery()) {
                if (!row.next()) throw new IllegalStateException("The demo repository has no initial commit.");
                return insertBranch(c, existing, "main", row.getString(1));
            }
        });
    }

    @Override public Branch createBranch(String repo, String name, String from) {
        return db.writeRepository(c -> {
            commit(c, repo, from);
            return insertBranch(c, repo, name, from);
        });
    }

    private Branch insertBranch(Connection c, String repo, String name, String head) throws SQLException {
        UUID id = UUID.randomUUID();
        try (var query = prepare(c, "INSERT INTO mpslab.branches(repo_id,id,name,head_id) VALUES (?, ?, ?, ?)",
                uuid(repo), id, name, uuid(head))) {
            query.executeUpdate();
        }
        return new Branch(id.toString(), name, head);
    }

    @Override
    public void deleteBranch(String repo, String branch, String expectedHead) {
        db.writeRepository(c -> {
            try (var query = prepare(c, "DELETE FROM mpslab.branches WHERE repo_id = ? AND id = ? AND head_id = ?",
                    uuid(repo), uuid(branch), uuid(expectedHead))) {
                if (query.executeUpdate() != 1) throw Problem.conflict("Branch head changed. Refresh and retry.");
            }
            return null;
        });
    }

    @Override
    public Commit publish(String repo, String branch, String expectedHead, String message, int edits, List<Change> roots) {
        return db.writeRepository(c -> {
            Branch current = branch(c, repo, branch, true);
            if (!current.head().equals(expectedHead)) throw Problem.conflict("Branch head changed. Refresh and retry.");
            Commit commit = insertCommit(c, repo, expectedHead, message, edits, roots);
            advance(c, uuid(repo), uuid(branch), uuid(commit.id()));
            return commit;
        });
    }

    @Override
    public MergeCommit mergeWithReport(String repo, String branch, String expectedHead, String source, String sourceHead, String message) {
        return db.writeRepository(c -> {
            UUID repository = uuid(repo), targetBranch = uuid(branch), sourceBranch = uuid(source);
            if (targetBranch.equals(sourceBranch)) throw new IllegalArgumentException("Choose a different source branch.");
            lockMergeHeads(c, repository, targetBranch, expectedHead, sourceBranch, sourceHead);
            UUID target = uuid(expectedHead), other = uuid(sourceHead);
            UUID base = mergeBase(c, repository, target, other);
            if (base.equals(other)) return new MergeCommit(commit(c, repo, expectedHead), List.of());
            Commit merged = insertRevision(c, repository, target, other, message, 0);
            UUID id = uuid(merged.id());
            var changes = blocks == null ? writeWholeMerge(c, repository, id, base, target, other)
                    : blocks.writeMerge(c, repository, id, base, target, other);
            attachRootCatalog(c, repository, id, target);
            advance(c, repository, targetBranch, id);
            return new MergeCommit(merged, changes);
        });
    }

    private static List<MergeRootChange> writeWholeMerge(Connection c, UUID repo, UUID commit, UUID base, UUID target, UUID source)
            throws SQLException {
        var ancestor = wholeRoots(c, repo, base);
        var ours = wholeRoots(c, repo, target);
        var theirs = wholeRoots(c, repo, source);
        var conflicts = new ArrayList<MergeConflict>();
        var merged = new HashMap<String, WholeRoot>();
        for (String root : keys(ours, theirs)) {
            var value = mergeWholeRoot(root, ancestor.get(root), ours.get(root), theirs.get(root), conflicts);
            if (value != null) merged.put(root, value);
        }
        if (conflicts.isEmpty()) {
            try (var membership = prepare(c, ROOT_MEMBERSHIP)) {
                for (String root : keys(ours, merged)) {
                    var next = merged.get(root);
                    if (Objects.equals(ours.get(root), next)) continue;
                    addMembership(membership, repo, commit, root, next == null ? null : next.hash(), next == null ? null : next.summary());
                }
                membership.executeBatch();
            }
            checkMergedTrees(c, repo, commit, conflicts);
        }
        if (!conflicts.isEmpty()) {
            throw rejected(base.toString(), source.toString(), target.toString(), changedRoots(ancestor, theirs, WholeRoot::summary),
                    conflicts, id -> ours.containsKey(id) ? ours.get(id).summary() : null);
        }
        return ordered(changedRoots(ours, merged, WholeRoot::summary));
    }

    private static WholeRoot mergeWholeRoot(String id, WholeRoot base, WholeRoot ours, WholeRoot theirs, List<MergeConflict> conflicts) {
        if (Objects.equals(ours, theirs) || Objects.equals(theirs, base)) return ours;
        if (Objects.equals(ours, base)) return theirs;
        if (base == null || ours == null || theirs == null) return choose(base, ours, theirs, conflicts, id, null, "this root");
        return new WholeRoot(mergeSummary(base.summary(), ours.summary(), theirs.summary(), conflicts),
                choose(base.hash(), ours.hash(), theirs.hash(), conflicts, id, null, "the root tree"));
    }

    private static Map<String, WholeRoot> wholeRoots(Connection c, UUID repo, UUID commit) throws SQLException {
        var result = new HashMap<String, WholeRoot>();
        try (var query = prepare(c, VISIBLE_ROOTS + "SELECT root_id, folder, label, concept, version_hash FROM visible WHERE version_hash IS NOT NULL",
                repo, commit, repo, repo); var rows = query.executeQuery()) {
            while (rows.next()) {
                var summary = new RootSummary(rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4));
                result.put(summary.id(), new WholeRoot(summary, rows.getString(5)));
            }
        }
        return result;
    }

    private static void checkMergedTrees(Connection c, UUID repo, UUID commit, List<MergeConflict> conflicts) throws SQLException {
        var nodes = new HashMap<String, String>();
        try (var query = prepare(c, VISIBLE_ROOTS + """
                SELECT v.root_id, p.tree FROM visible v JOIN mpslab.root_versions p ON p.repo_id = ? AND p.hash = v.version_hash
                ORDER BY v.root_id
                """, repo, commit, repo, repo, repo)) {
            query.setFetchSize(128);
            try (var rows = query.executeQuery()) {
                while (rows.next()) checkTree(rows.getString(1), JSON.fromJson(rows.getString(2), Node.class), nodes, conflicts);
            }
        }
    }

    private static void lockMergeHeads(Connection c, UUID repo, UUID target, String head, UUID source, String sourceHead) throws SQLException {
        try (var query = prepare(c, """
                SELECT id, head_id FROM mpslab.branches WHERE repo_id = ? AND id IN (?, ?) ORDER BY id FOR UPDATE
                """, repo, target, source); var rows = query.executeQuery()) {
            int found = 0;
            while (rows.next()) {
                boolean isTarget = target.equals(rows.getObject(1, UUID.class));
                if (!rows.getString(2).equals(isTarget ? head : sourceHead)) {
                    throw Problem.conflict((isTarget ? "Target" : "Source") + " branch head changed. Refresh and retry.");
                }
                found++;
            }
            if (found != 2) throw Problem.missing("Branch was not found.");
        }
    }

    private static UUID mergeBase(Connection c, UUID repo, UUID target, UUID source) throws SQLException {
        try (var query = prepare(c, MERGE_BASE, target, source, repo, repo); var rows = query.executeQuery()) {
            if (!rows.next()) throw Problem.conflict("The branches have no common commit.");
            UUID base = rows.getObject(1, UUID.class);
            if (rows.next()) throw Problem.conflict("The branches have multiple merge bases.");
            return base;
        }
    }

    private static void advance(Connection c, UUID repo, UUID branch, UUID head) throws SQLException {
        try (var query = prepare(c, "UPDATE mpslab.branches SET head_id = ? WHERE repo_id = ? AND id = ?", head, repo, branch)) {
            query.executeUpdate();
        }
    }

    private Commit insertRevision(Connection c, UUID repo, UUID parent, UUID mergeParent, String message, int edits) throws SQLException {
        String sql = "INSERT INTO mpslab.commits(repo_id,id,parent_id,message,edit_count"
                + (mergeParent == null ? ") VALUES (?,?,?,?,?)" : ",merge_parent_id) VALUES (?,?,?,?,?,?)")
                + " RETURNING " + COMMIT_COLUMNS;
        UUID id = UUID.randomUUID();
        Object[] args = mergeParent == null ? new Object[]{repo, id, parent, message, edits}
                : new Object[]{repo, id, parent, message, edits, mergeParent};
        try (var query = prepare(c, sql, args); var row = query.executeQuery()) {
            row.next();
            return commit(row);
        }
    }

    private Commit insertCommit(Connection c, String repo, String parent, String message, int edits, List<Change> roots) throws SQLException {
        UUID repository = uuid(repo);
        UUID firstParent = parent == null ? null : uuid(parent);
        Commit commit = insertRevision(c, repository, firstParent, null, message, edits);
        UUID id = uuid(commit.id());
        if (blocks != null) {
            blocks.writeRoots(c, repository, id, firstParent, roots);
        } else {
            writeWholeRoots(c, repository, id, roots);
        }
        attachRootCatalog(c, repository, id, firstParent);
        return commit;
    }

    private static void attachRootCatalog(Connection c, UUID repo, UUID commit, UUID parent) throws SQLException {
        try (var query = prepare(c, "SELECT mpslab.attach_root_catalog(?,?,?)", repo, commit, parent)) {
            query.execute();
        }
    }

    private static void writeWholeRoots(Connection c, UUID repo, UUID id, List<Change> roots) throws SQLException {
        try (var versions = prepare(c, "INSERT INTO mpslab.root_versions(repo_id, hash, tree) VALUES (?, ?, ?::jsonb) ON CONFLICT DO NOTHING");
             var membership = prepare(c, ROOT_MEMBERSHIP)) {
            for (Change change : roots) {
                String hash = null;
                RootSummary summary = change.summary();
                if (summary != null) {
                    String json = JSON.toJson(change.tree());
                    hash = digest(json);
                    versions.setObject(1, repo);
                    versions.setString(2, hash);
                    versions.setString(3, json);
                    versions.addBatch();
                }
                addMembership(membership, repo, id, change.id(), hash, summary);
            }
            versions.executeBatch();
            membership.executeBatch();
        }
    }

    private static void addMembership(PreparedStatement statement, UUID repo, UUID commit, String root, String hash, RootSummary summary)
            throws SQLException {
        statement.setObject(1, repo);
        statement.setObject(2, commit);
        statement.setString(3, root);
        statement.setString(4, hash);
        statement.setString(5, summary == null ? null : summary.folder());
        statement.setString(6, summary == null ? null : summary.label());
        statement.setString(7, summary == null ? null : summary.concept());
        statement.addBatch();
    }

    @Override
    public void recordEdits(String repo, String branch, String head, Batch batch, List<Edit> applied) {
        db.write(c -> {
            try (var insert = prepare(c, """
                    INSERT INTO mpslab.working_copy_edit_log
                        (repo_id, branch_id, base_head, epoch, batch_id, base_revision, submitted_edits, applied_edits)
                    VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb)
                    """, uuid(repo), uuid(branch), uuid(head), uuid(batch.epoch()), uuid(batch.id()), batch.revision(),
                    JSON.toJson(batch.edits()), JSON.toJson(applied))) {
                insert.executeUpdate();
            }
            return null;
        });
    }

    @Override
    public int clear() {
        return db.write(c -> {
            Inspector.clearRecordings(c, db);
            try (var statement = c.createStatement()) {
                statement.execute("TRUNCATE TABLE mpslab.working_copy_edit_log");
                return statement.executeUpdate("DELETE FROM mpslab.repositories");
            }
        });
    }

    static String digest(String input) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }
    private static UUID uuid(String value) { return UUID.fromString(value); }
    private static Repository repository(ResultSet row) throws SQLException { return new Repository(row.getString(1), row.getString(2), row.getString(3)); }
    private static Branch branch(ResultSet row) throws SQLException { return new Branch(row.getString(1), row.getString(2), row.getString(3)); }
    private Commit commit(ResultSet row) throws SQLException {
        String parent = row.getString(2);
        String second = row.getString(6);
        return new Commit(row.getString(1), parent, row.getString(3), row.getObject(4, java.time.OffsetDateTime.class).toInstant().toString(),
                row.getInt(5), second == null ? null : List.of(parent, second));
    }
}
