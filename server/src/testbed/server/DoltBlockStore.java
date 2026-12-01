package testbed.server;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static testbed.server.Database.prepare;
import static testbed.server.BlockLayout.*;
import static testbed.shared.Wire.*;

final class DoltBlockStore {
    private static final int ROOTS_PER_QUERY = 512;
    private final BlockLayout layout;

    private record StoredRoot(RootSummary summary, Layout layout) {}
    @FunctionalInterface private interface Write<T> { void add(String id, T value) throws SQLException; }

    DoltBlockStore(int byteLimit) { this.layout = new BlockLayout(byteLimit); }

    Root findRoot(Connection c, String repo, String revision, String id) throws SQLException {
        var root = load(c, repo, revision, List.of(id)).get(id);
        return root == null ? null : new Root(root.summary().folder(), reconstruct(id, root.layout()));
    }

    List<Root> snapshot(Connection c, String repo, String revision) throws SQLException {
        var roots = load(c, repo, revision, List.of());
        var result = new ArrayList<Root>(roots.size());
        for (var root : roots.values()) {
            result.add(new Root(root.summary().folder(), reconstruct(root.summary().id(), root.layout())));
        }
        return result;
    }

    List<MergeConflict> mergeConflicts(Connection c, String repo) throws SQLException {
        var conflicts = new ArrayList<MergeConflict>();
        var nodes = new HashMap<String, String>();
        for (var root : load(c, repo, null, List.of()).values()) {
            validateMerged(root.summary().id(), root.layout(), nodes, conflicts);
        }
        return conflicts;
    }

    void writeRoots(Connection c, String repo, List<Store.Change> roots) throws SQLException {
        if (roots.isEmpty()) return;
        var putIds = roots.stream().filter(change -> change.tree() != null).map(Store.Change::id).toList();
        var existing = new LinkedHashMap<String, StoredRoot>();
        for (int from = 0; from < putIds.size(); from += ROOTS_PER_QUERY) {
            existing.putAll(load(c, repo, null, putIds.subList(from, Math.min(from + ROOTS_PER_QUERY, putIds.size()))));
        }
        boolean hasLegacyValues = existing.values().stream().anyMatch(root -> !root.layout().values().isEmpty());
        try (var removeRoot = prepare(c, "DELETE FROM roots WHERE repo_id = ? AND root_id = ?");
             var putRoot = prepare(c, """
                     INSERT INTO roots (repo_id, root_id, folder, label, concept) VALUES (?, ?, ?, ?, ?)
                     ON DUPLICATE KEY UPDATE folder = VALUES(folder), label = VALUES(label), concept = VALUES(concept)
                     """);
             var putBlock = prepare(c, """
                     INSERT INTO node_blocks (repo_id, root_id, block_id, payload) VALUES (?, ?, ?, ?)
                     ON DUPLICATE KEY UPDATE payload = VALUES(payload)
                     """);
             var removeValues = hasLegacyValues ? prepare(c, "DELETE FROM node_values WHERE repo_id = ? AND root_id = ? AND node_id = ?") : null;
             var removeBlock = prepare(c, "DELETE FROM node_blocks WHERE repo_id = ? AND root_id = ? AND block_id = ?")) {
            for (var change : roots) {
                String root = change.id();
                if (change.tree() == null) {
                    batch(removeRoot, repo, root);
                    continue;
                }
                var metadata = change.summary();
                var prior = existing.get(root);
                if (prior == null || !prior.summary().equals(metadata)) {
                    batch(putRoot, repo, root, metadata.folder(), metadata.label(), metadata.concept());
                }
                var before = prior == null ? Layout.empty() : prior.layout();
                var after = layout.plan(change.tree(), before);
                upserted(before.blocks(), after.blocks(), (id, block) -> batch(putBlock, repo, root, id, block.json()));
                if (removeValues != null) removed(before.values(), after.values(), removeValues, repo, root);
                removed(before.blocks(), after.blocks(), removeBlock, repo, root);
            }
            removeRoot.executeBatch();
            putRoot.executeBatch();
            putBlock.executeBatch();
            if (removeValues != null) removeValues.executeBatch();
            removeBlock.executeBatch();
        }
    }

    private static Map<String, StoredRoot> load(Connection c, String repo, String revision, List<String> ids) throws SQLException {
        String timeTravel = revision == null ? "" : " AS OF ?";
        String scope = timeTravel + " WHERE repo_id = ?";
        var arguments = new ArrayList<Object>();
        if (revision != null) arguments.add(revision);
        arguments.add(repo);
        if (!ids.isEmpty()) {
            scope += " AND root_id IN (" + String.join(", ", Collections.nCopies(ids.size(), "?")) + ")";
            arguments.addAll(ids);
        }
        var params = arguments.toArray();
        var roots = new LinkedHashMap<String, StoredRoot>();
        try (var query = prepare(c, "SELECT root_id, folder, label, concept FROM roots" + scope + " ORDER BY root_id", params);
             var result = query.executeQuery()) {
            while (result.next()) {
                var summary = new RootSummary(result.getString(1), result.getString(2), result.getString(3), result.getString(4));
                roots.put(summary.id(), new StoredRoot(summary, Layout.empty()));
            }
        }
        if (roots.isEmpty()) return roots;
        try (var query = prepare(c, "SELECT root_id, block_id, payload FROM node_blocks" + scope, params);
             var result = query.executeQuery()) {
            while (result.next()) {
                stored(roots, result.getString(1)).blocks().put(result.getString(2), Block.parse(result.getString(3)));
            }
        }
        if (roots.values().stream().anyMatch(root -> root.layout().hasExternalValues()) && DoltDatabase.legacyValues(c, revision)) {
            try (var query = prepare(c, "SELECT root_id, node_id, properties FROM node_values" + scope, params);
                 var result = query.executeQuery()) {
                while (result.next()) {
                    stored(roots, result.getString(1)).values().put(result.getString(2), JSON.fromJson(result.getString(3), PROPERTY_TYPE));
                }
            }
        }
        return roots;
    }

    private static Layout stored(Map<String, StoredRoot> roots, String id) {
        var root = roots.get(id);
        if (root == null) throw new IllegalStateException("Block rows reference missing root " + id + ".");
        return root.layout();
    }

    private static <T> void upserted(Map<String, T> previous, Map<String, T> next, Write<T> write) throws SQLException {
        for (var row : next.entrySet()) {
            if (!Objects.equals(previous.get(row.getKey()), row.getValue())) write.add(row.getKey(), row.getValue());
        }
    }

    private static void removed(Map<String, ?> previous, Map<String, ?> next, PreparedStatement statement, String repo, String root) throws SQLException {
        for (String id : previous.keySet()) {
            if (!next.containsKey(id)) batch(statement, repo, root, id);
        }
    }

    private static void batch(PreparedStatement statement, Object... args) throws SQLException {
        for (int index = 0; index < args.length; index++) statement.setObject(index + 1, args[index]);
        statement.addBatch();
    }
}
