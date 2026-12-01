package testbed.server;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static testbed.server.BlockLayout.*;
import static testbed.server.Database.prepare;
import static testbed.server.MergeReports.*;
import static testbed.server.PostgresStore.ANCESTRY;
import static testbed.server.PostgresStore.digest;
import static testbed.shared.Wire.*;

final class PostgresBlockStore {
    private static final String VISIBLE_ROOTS = """
            SELECT entry.root_id, entry.folder, entry.label, entry.concept
            FROM mpslab.commit_root_catalogs link
            JOIN mpslab.root_catalog_entries entry USING (repo_id, catalog_id)
            WHERE link.repo_id = ? AND link.commit_id = ?
            """;
    private static final String VISIBLE_BLOCKS = ANCESTRY + """
            , visible AS (
                SELECT DISTINCT ON (b.root_id, b.block_id) b.repo_id, b.root_id, b.block_id, b.version_hash
                FROM history h JOIN mpslab.commit_blocks b ON b.commit_id = h.id AND b.repo_id = ?
                WHERE b.root_id = ANY (?)
                ORDER BY b.root_id, b.block_id, h.distance
            )
            SELECT v.root_id, v.block_id, p.payload
            FROM visible v JOIN mpslab.block_versions p ON p.repo_id = v.repo_id AND p.hash = v.version_hash
            """;
    private static final String VISIBLE_LEGACY_VALUES = ANCESTRY + """
            , visible AS (
                SELECT DISTINCT ON (n.root_id, n.node_id) n.repo_id, n.root_id, n.node_id, n.value_hash
                FROM history h JOIN mpslab.legacy_node_value_links n ON n.commit_id = h.id AND n.repo_id = ?
                WHERE n.root_id = ANY (?)
                ORDER BY n.root_id, n.node_id, h.distance
            )
            SELECT v.root_id, v.node_id, p.properties
            FROM visible v JOIN mpslab.node_values p ON p.repo_id = v.repo_id AND p.hash = v.value_hash
            """;

    record StoredRoot(RootSummary summary, Layout layout) {}
    private final BlockLayout planner;
    private final boolean legacyValues;

    PostgresBlockStore(int byteLimit, boolean legacyValues) {
        this.planner = new BlockLayout(byteLimit);
        this.legacyValues = legacyValues;
    }

    Root findRoot(Connection c, UUID repo, UUID commit, String id) throws SQLException {
        var root = load(c, repo, commit, List.of(id)).get(id);
        return root == null ? null : new Root(root.summary().folder(), reconstruct(id, root.layout()));
    }

    List<Root> snapshot(Connection c, UUID repo, UUID commit) throws SQLException {
        var result = new ArrayList<Root>();
        for (var root : load(c, repo, commit, null).values()) {
            result.add(new Root(root.summary().folder(), reconstruct(root.summary().id(), root.layout())));
        }
        return result;
    }

    void writeRoots(Connection c, UUID repo, UUID commit, UUID parent, List<Store.Change> changes) throws SQLException {
        if (changes.isEmpty()) return;
        var before = parent == null ? Map.<String, StoredRoot>of()
                : load(c, repo, parent, changes.stream().map(Store.Change::id).toList());
        var after = new LinkedHashMap<String, StoredRoot>();
        for (var change : changes) {
            if (change.tree() != null) {
                var layout = planner.plan(change.tree(), layoutOf(before.get(change.id())));
                after.put(change.id(), new StoredRoot(change.summary(), layout));
            }
        }
        writeDelta(c, repo, commit, before, after);
    }

    List<MergeRootChange> writeMerge(Connection c, UUID repo, UUID commit, UUID base, UUID target, UUID source) throws SQLException {
        var ancestor = load(c, repo, base, null);
        var ours = load(c, repo, target, null);
        var theirs = load(c, repo, source, null);
        var merged = new LinkedHashMap<String, StoredRoot>();
        var conflicts = new ArrayList<MergeConflict>();
        for (String root : keys(ours, theirs)) {
            var value = mergeRoot(root, ancestor.get(root), ours.get(root), theirs.get(root), conflicts);
            if (value != null) merged.put(root, value);
        }
        if (conflicts.isEmpty()) {
            var nodes = new HashMap<String, String>();
            merged.forEach((root, value) -> validateMerged(root, value.layout(), nodes, conflicts));
        }
        if (!conflicts.isEmpty()) {
            throw rejected(base.toString(), source.toString(), target.toString(), changedRoots(ancestor, theirs, StoredRoot::summary),
                    conflicts, id -> ours.containsKey(id) ? ours.get(id).summary() : null);
        }
        writeDelta(c, repo, commit, ours, merged);
        return ordered(changedRoots(ours, merged, StoredRoot::summary));
    }

    private static StoredRoot mergeRoot(String id, StoredRoot base, StoredRoot ours, StoredRoot theirs, List<MergeConflict> conflicts) {
        if (Objects.equals(ours, theirs) || Objects.equals(theirs, base)) return ours;
        if (Objects.equals(ours, base)) return theirs;
        if (base == null || ours == null || theirs == null) return choose(base, ours, theirs, conflicts, id, null, "this root");
        var summary = mergeSummary(base.summary(), ours.summary(), theirs.summary(), conflicts);
        return new StoredRoot(summary, new Layout(
                mergeRows(id, "node block", base.layout().blocks(), ours.layout().blocks(), theirs.layout().blocks(), conflicts),
                mergeRows(id, "node properties", base.layout().values(), ours.layout().values(), theirs.layout().values(), conflicts)));
    }

    private static <T> Map<String, T> mergeRows(String root, String kind, Map<String, T> base, Map<String, T> ours,
                                                Map<String, T> theirs, List<MergeConflict> conflicts) {
        var result = new LinkedHashMap<String, T>();
        for (String key : keys(ours, theirs)) {
            T value = choose(base.get(key), ours.get(key), theirs.get(key), conflicts, root, key, "this " + kind);
            if (value != null) result.put(key, value);
        }
        return result;
    }

    private Map<String, StoredRoot> load(Connection c, UUID repo, UUID commit, List<String> ids) throws SQLException {
        var roots = new LinkedHashMap<String, StoredRoot>();
        if (ids == null) {
            readSummaries(c, roots, VISIBLE_ROOTS + " ORDER BY entry.root_id", repo, commit);
        } else {
            var scope = c.createArrayOf("text", ids.toArray());
            try {
                readSummaries(c, roots, VISIBLE_ROOTS + " AND entry.root_id = ANY (?)", repo, commit, scope);
            } finally {
                scope.free();
            }
        }
        if (roots.isEmpty()) return roots;
        var visibleIds = c.createArrayOf("text", roots.keySet().toArray());
        try {
            try (var blocks = prepare(c, VISIBLE_BLOCKS, repo, commit, repo, repo, visibleIds)) {
                blocks.setFetchSize(128);
                try (var rows = blocks.executeQuery()) {
                    while (rows.next()) {
                        roots.get(rows.getString(1)).layout().blocks().put(rows.getString(2), Block.parse(rows.getString(3)));
                    }
                }
            }
            if (legacyValues && roots.values().stream().anyMatch(root -> root.layout().hasExternalValues())) {
                try (var values = prepare(c, VISIBLE_LEGACY_VALUES, repo, commit, repo, repo, visibleIds)) {
                    values.setFetchSize(128);
                    try (var rows = values.executeQuery()) {
                        while (rows.next()) {
                            roots.get(rows.getString(1)).layout().values().put(rows.getString(2),
                                    JSON.fromJson(rows.getString(3), PROPERTY_TYPE));
                        }
                    }
                }
            }
        } finally {
            visibleIds.free();
        }
        return roots;
    }

    private static void readSummaries(Connection c, Map<String, StoredRoot> roots, String sql, Object... args) throws SQLException {
        try (var query = prepare(c, sql, args); var rows = query.executeQuery()) {
            while (rows.next()) {
                var summary = new RootSummary(rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4));
                roots.put(summary.id(), new StoredRoot(summary, Layout.empty()));
            }
        }
    }

    private void writeDelta(Connection c, UUID repo, UUID commit, Map<String, StoredRoot> before,
                            Map<String, StoredRoot> after) throws SQLException {
        try (var roots = prepare(c, """
                     INSERT INTO mpslab.commit_roots(repo_id,commit_id,root_id,deleted,folder,label,concept) VALUES (?,?,?,?,?,?,?)
                     """);
             var versions = prepare(c, """
                     INSERT INTO mpslab.block_versions(repo_id,hash,payload,payload_bytes) VALUES (?,?,?::jsonb,?) ON CONFLICT DO NOTHING
                     """);
             var blocks = prepare(c, """
                     INSERT INTO mpslab.commit_blocks(repo_id,commit_id,root_id,block_id,version_hash) VALUES (?,?,?,?,?)
                     """);
             var values = legacyValues ? prepare(c, """
                     INSERT INTO mpslab.node_values(repo_id,hash,properties) VALUES (?,?,?::jsonb) ON CONFLICT DO NOTHING
                     """) : null;
             var valueLinks = legacyValues ? prepare(c, """
                     INSERT INTO mpslab.legacy_node_value_links(repo_id,commit_id,root_id,node_id,value_hash) VALUES (?,?,?,?,?)
                     """) : null) {
            for (String root : keys(before, after)) {
                var prior = before.get(root);
                var next = after.get(root);
                if (Objects.equals(prior, next)) continue;
                var summary = next == null ? null : next.summary();
                if (!Objects.equals(prior == null ? null : prior.summary(), summary)) {
                    batch(roots, repo, commit, root, summary == null, summary == null ? null : summary.folder(),
                            summary == null ? null : summary.label(), summary == null ? null : summary.concept());
                }
                var from = layoutOf(prior);
                var to = layoutOf(next);
                for (String id : keys(from.blocks(), to.blocks())) {
                    var old = from.blocks().get(id);
                    var block = to.blocks().get(id);
                    if (Objects.equals(old, block)) continue;
                    String hash = null;
                    if (block != null) {
                        String payload = block.json();
                        hash = digest(payload);
                        batch(versions, repo, hash, payload, bytes(payload));
                    }
                    batch(blocks, repo, commit, root, id, hash);
                }
                if (valueLinks != null) {
                    for (String id : keys(from.values(), to.values())) {
                        var properties = to.values().get(id);
                        if (Objects.equals(from.values().get(id), properties)) continue;
                        String hash = null;
                        if (properties != null) {
                            String payload = JSON.toJson(properties, PROPERTY_TYPE);
                            hash = digest(payload);
                            batch(values, repo, hash, payload);
                        }
                        batch(valueLinks, repo, commit, root, id, hash);
                    }
                }
            }
            for (var statement : List.of(roots, versions, blocks)) statement.executeBatch();
            if (valueLinks != null) {
                values.executeBatch();
                valueLinks.executeBatch();
            }
        }
    }

    private static Layout layoutOf(StoredRoot root) { return root == null ? Layout.empty() : root.layout(); }

    private static void batch(PreparedStatement statement, Object... args) throws SQLException {
        for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
        statement.addBatch();
    }
}
