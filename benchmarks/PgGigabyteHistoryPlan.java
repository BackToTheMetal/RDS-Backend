package testbed.server;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;

import static testbed.server.Database.prepare;
import static testbed.shared.Wire.JSON;

public final class PgGigabyteHistoryPlan {
    private record Scan(String type, int rows, int loops) {}
    private record Plan(int refs, int tableRows, double executionMs, int ancestors, Scan parentScan) {}

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        if (port == 54832 || port == 5432) throw new IllegalArgumentException("Use the isolated benchmark.");
        String url = "jdbc:postgresql://127.0.0.1:" + port + "/mpsbench_gigabyte_main_postgres_blocks?prepareThreshold=0";
        try (var c = DriverManager.getConnection(url, "bench", "");
             var out = Files.newBufferedWriter(Path.of(args[1]))) {
            UUID repo;
            UUID commit;
            try (var q = prepare(c, "SELECT repo_id, head_id FROM mpslab.branches WHERE name = 'main'"); var rows = q.executeQuery()) {
                if (!rows.next()) throw new IllegalStateException("The benchmark main branch is missing.");
                repo = rows.getObject(1, UUID.class);
                commit = rows.getObject(2, UUID.class);
            }
            try (var stmt = c.createStatement()) {
                stmt.execute("CREATE TEMP TABLE commits (LIKE mpslab.commits INCLUDING INDEXES)");
            }
            try (var q = prepare(c, "SELECT count(*) FROM mpslab.branches WHERE repo_id = ? AND name LIKE 'topic-%'", repo);
                 var rows = q.executeQuery()) {
                rows.next();
                int refs = rows.getInt(1) + 1;
                for (int count : new int[]{1, refs}) {
                    out.write(JSON.toJson(explain(c, repo, commit, count)));
                    out.newLine();
                }
            }
        }
    }

    private static Plan explain(Connection c, UUID repo, UUID head, int refs) throws SQLException {
        try (var stmt = c.createStatement()) { stmt.execute("TRUNCATE pg_temp.commits"); }
        int records;
        try (var insert = prepare(c, """
                WITH RECURSIVE reachable(id, parent_id) AS (
                    SELECT c.id, c.parent_id FROM mpslab.branches b JOIN mpslab.commits c
                        ON c.repo_id = b.repo_id AND c.id = b.head_id
                    WHERE b.repo_id = ? AND (b.name = 'main' OR (? AND b.name LIKE 'topic-%'))
                    UNION
                    SELECT c.id, c.parent_id FROM reachable p JOIN mpslab.commits c
                        ON c.repo_id = ? AND c.id = p.parent_id
                )
                INSERT INTO pg_temp.commits
                SELECT c.* FROM mpslab.commits c JOIN reachable r USING (id) WHERE c.repo_id = ?
                ORDER BY c.created_at
                """, repo, refs > 1, repo, repo)) {
            records = insert.executeUpdate();
        }
        try (var stmt = c.createStatement()) { stmt.execute("ANALYZE pg_temp.commits"); }
        String sql = PostgresStore.ANCESTRY.replace("mpslab.", "pg_temp.") + """
                SELECT id, parent_id, message, created_at, edit_count, merge_parent_id
                FROM pg_temp.commits JOIN history USING (id) WHERE repo_id = ? ORDER BY distance LIMIT 26 OFFSET 0
                """;
        try (var q = prepare(c, "EXPLAIN (ANALYZE, TIMING OFF, FORMAT JSON) " + sql, repo, head, repo, repo);
             var rows = q.executeQuery()) {
            rows.next();
            var document = JsonParser.parseString(rows.getString(1)).getAsJsonArray().get(0).getAsJsonObject();
            var recursive = find(document.getAsJsonObject("Plan"), "Node Type", "Recursive Union");
            var parent = find(recursive, "Alias", "c");
            if (parent == null) throw new IllegalStateException("The recursive parent access is missing.");
            return new Plan(refs, records, document.get("Execution Time").getAsDouble(),
                    recursive.get("Actual Rows").getAsInt(), new Scan(parent.get("Node Type").getAsString(),
                    parent.get("Actual Rows").getAsInt(), parent.get("Actual Loops").getAsInt()));
        }
    }

    private static JsonObject find(JsonObject plan, String key, String value) {
        if (plan.has(key) && value.equals(plan.get(key).getAsString())) return plan;
        if (plan.has("Plans")) {
            for (var node : plan.getAsJsonArray("Plans")) {
                var match = find(node.getAsJsonObject(), key, value);
                if (match != null) return match;
            }
        }
        return null;
    }
}
