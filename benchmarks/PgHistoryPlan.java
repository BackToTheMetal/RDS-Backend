package testbed.server;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import testbed.shared.Wire.RootSummary;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static testbed.server.Database.prepare;
import static testbed.shared.Wire.JSON;

public final class PgHistoryPlan {
    private static final String PARENT_LOOKUP = """
            WITH RECURSIVE history(id, previous, distance) AS (
                SELECT id, parent_id, 0 AS distance
                FROM mpslab.commits WHERE repo_id = ? AND id = ?
                UNION ALL
                SELECT c.id, c.parent_id, h.distance + 1
                FROM history h
                JOIN LATERAL (
                    SELECT id, parent_id FROM mpslab.commits
                    WHERE id = h.previous AND repo_id = ? LIMIT 1
                ) c ON true
            )
            """;

    private record Scan(String type, long loops, long rowsPerLoop) {}
    private record Report(String profile, String checkpoint, int ancestors, double executionMs, int hits, int reads,
                          List<Scan> commitScans, List<Scan> catalogScans) {}
    private record Trial(Report plan, List<Long> samples) {}
    private record Catalog(Trial lookup, Report scalePage, long versions, long entries, long links, long mainVersions, long bytes) {}
    private record Checkpoint(String profile, int commitRows, Trial defaultQuery, Trial parentLookup, Catalog catalog) {}

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        if (port == 54832 || port == 5432) throw new IllegalArgumentException("Use the disposable benchmark PostgreSQL.");
        try (var out = Files.newBufferedWriter(Path.of(args[1]));
             var diagnostic = args.length > 2 ? Files.newBufferedWriter(Path.of(args[2])) : null) {
            for (String profile : List.of("postgres", "postgres-blocks")) {
                boolean blocks = profile.endsWith("-blocks");
                String database = "mpsbench_history_main_" + profile.replace('-', '_');
                // Use a fresh server plan for each timed statement.
                String url = "jdbc:postgresql://127.0.0.1:" + port + "/" + database + "?prepareThreshold=0";
                try (var c = DriverManager.getConnection(url, "bench", "")) {
                    c.setReadOnly(true);
                    UUID repo, head, first;
                    try (var q = prepare(c, "SELECT repo_id, head_id FROM mpslab.branches WHERE name = 'main'"); var r = q.executeQuery()) {
                        if (!r.next()) throw new IllegalStateException("No main branch in " + database);
                        repo = r.getObject(1, UUID.class);
                        head = r.getObject(2, UUID.class);
                    }
                    try (var q = prepare(c, "SELECT id FROM mpslab.commits WHERE parent_id IS NULL"); var r = q.executeQuery()) {
                        if (!r.next()) throw new IllegalStateException("No initial commit in " + database);
                        first = r.getObject(1, UUID.class);
                    }
                    String page = """
                            , visible AS (
                                SELECT DISTINCT ON (r.root_id) r.root_id, r.folder, r.label, r.concept, %s
                                FROM history h JOIN mpslab.commit_roots r ON r.commit_id = h.id AND r.repo_id = ?
                                ORDER BY r.root_id, h.distance
                            )
                            SELECT root_id, folder, label, concept FROM visible WHERE %s
                            ORDER BY folder COLLATE "C", label COLLATE "C", root_id COLLATE "C" LIMIT ? OFFSET ?
                            """.formatted(blocks ? "r.deleted" : "r.version_hash", blocks ? "NOT deleted" : "version_hash IS NOT NULL");
                    String sql = PostgresStore.ANCESTRY + page;
                    var mature = explain(c, profile, "mature", sql, repo, head, repo, repo, 26, 0);
                    for (var report : List.of(explain(c, profile, "initial", sql, repo, first, repo, repo, 26, 0), mature)) {
                        out.write(JSON.toJson(report));
                        out.newLine();
                    }
                    if (diagnostic != null) {
                        var result = measureCheckpoint(c, profile, sql, PARENT_LOOKUP + page, repo, head, mature.ancestors());
                        diagnostic.write(JSON.toJson(result));
                        diagnostic.newLine();
                    }
                }
            }
        }
    }

    private static Report explain(Connection c, String profile, String checkpoint, String sql, Object... parameters)
            throws SQLException {
        try (var q = prepare(c, "EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, FORMAT JSON) " + sql, parameters); var r = q.executeQuery()) {
            r.next();
            var result = JsonParser.parseString(r.getString(1)).getAsJsonArray().get(0).getAsJsonObject();
            var plan = result.getAsJsonObject("Plan");
            var commitScans = new ArrayList<Scan>();
            var catalogScans = new ArrayList<Scan>();
            relationScans(plan, "commits", commitScans);
            relationScans(plan, "root_catalog_entries", catalogScans);
            return new Report(profile, checkpoint, ancestorRows(plan), result.get("Execution Time").getAsDouble(),
                    plan.get("Shared Hit Blocks").getAsInt(), plan.get("Shared Read Blocks").getAsInt(), commitScans, catalogScans);
        }
    }

    private static Checkpoint measureCheckpoint(Connection c, String profile, String sql, String lookup, UUID repo,
                                                 UUID head, int mainAncestors) throws SQLException {
        var expected = page(c, sql, repo, head, repo, repo, 26, 0);
        var catalog = measureCatalog(c, profile, repo, head, expected);
        c.setReadOnly(false);
        try (var stmt = c.createStatement()) {
            stmt.execute("CREATE TEMP TABLE commits (LIKE mpslab.commits INCLUDING INDEXES)");
            stmt.execute("CREATE TEMP TABLE commit_roots (LIKE mpslab.commit_roots INCLUDING INDEXES)");
        }
        int commitRows;
        try (var insert = prepare(c, """
                WITH RECURSIVE reachable(id, parent_id) AS (
                    SELECT c.id, c.parent_id FROM mpslab.branches b
                    JOIN mpslab.commits c ON c.id = b.head_id AND c.repo_id = b.repo_id
                    WHERE b.repo_id = ? AND (b.name = 'main' OR b.name BETWEEN 'topic-01' AND 'topic-08')
                    UNION
                    SELECT c.id, c.parent_id FROM reachable p
                    JOIN mpslab.commits c ON c.id = p.parent_id AND c.repo_id = ?
                )
                INSERT INTO pg_temp.commits
                SELECT c.* FROM reachable p JOIN mpslab.commits c ON c.id = p.id AND c.repo_id = ?
                ORDER BY c.created_at
                """, repo, repo, repo)) {
            commitRows = insert.executeUpdate();
        }
        if (commitRows != mainAncestors + 8 * 12) throw new IllegalStateException("Nine-ref checkpoint is incomplete.");
        try (var stmt = c.createStatement()) {
            stmt.execute("""
                    INSERT INTO pg_temp.commit_roots
                    SELECT r.* FROM mpslab.commit_roots r JOIN pg_temp.commits c
                    ON r.repo_id = c.repo_id AND r.commit_id = c.id
                    ORDER BY c.created_at, r.root_id
                    """);
            stmt.execute("ANALYZE pg_temp.commits");
            stmt.execute("ANALYZE pg_temp.commit_roots");
        }
        c.setReadOnly(true);
        String original = sql.replace("mpslab.", "pg_temp.");
        String indexed = lookup.replace("mpslab.", "pg_temp.");
        return new Checkpoint(profile, commitRows,
                trial(c, profile, "nine-refs", original, expected, repo, head, repo, repo, 26, 0),
                trial(c, profile, "nine-refs", indexed, expected, repo, head, repo, repo, 26, 0), catalog);
    }

    private static Catalog measureCatalog(Connection c, String profile, UUID repo, UUID head, List<RootSummary> expected)
            throws SQLException {
        try (var q = prepare(c, "SELECT to_regclass('mpslab.commit_root_catalogs') IS NOT NULL"); var rows = q.executeQuery()) {
            rows.next();
            if (!rows.getBoolean(1)) return null;
        }
        var lookup = trial(c, profile, "catalog", PostgresStore.ROOT_PAGE, expected, 0, 26, repo, head);
        var scalePage = explainScalePage(c.getMetaData().getURL(), profile);
        try (var q = prepare(c, PostgresStore.ANCESTRY + """
                SELECT (SELECT count(*) FROM mpslab.root_catalogs WHERE repo_id = ?),
                       (SELECT count(*) FROM mpslab.root_catalog_entries WHERE repo_id = ?),
                       (SELECT count(*) FROM mpslab.commit_root_catalogs WHERE repo_id = ?),
                       (SELECT count(DISTINCT link.catalog_id) FROM history
                        JOIN mpslab.commit_root_catalogs link ON link.commit_id = history.id WHERE link.repo_id = ?),
                       pg_total_relation_size('mpslab.root_catalogs') + pg_total_relation_size('mpslab.root_catalog_entries')
                           + pg_total_relation_size('mpslab.commit_root_catalogs')
                """, repo, head, repo, repo, repo, repo, repo); var rows = q.executeQuery()) {
            rows.next();
            return new Catalog(lookup, scalePage, rows.getLong(1), rows.getLong(2), rows.getLong(3), rows.getLong(4), rows.getLong(5));
        }
    }

    private static Report explainScalePage(String historyUrl, String profile) throws SQLException {
        try (var scale = DriverManager.getConnection(historyUrl.replace("mpsbench_history_main_", "mpsbench_scale_main_"), "bench", "")) {
            scale.setReadOnly(true);
            try (var q = prepare(scale, "SELECT repo_id, head_id FROM mpslab.branches WHERE name = 'main'"); var rows = q.executeQuery()) {
                if (!rows.next()) throw new IllegalStateException("No main branch for the large corpus.");
                return explain(scale, profile, "catalog-scale", PostgresStore.ROOT_PAGE, 1974, 26,
                        rows.getObject(1, UUID.class), rows.getObject(2, UUID.class));
            }
        }
    }

    private static Trial trial(Connection c, String profile, String checkpoint, String sql, List<RootSummary> expected, Object... parameters)
            throws SQLException {
        var samples = new ArrayList<Long>();
        for (int index = -2; index < 7; index++) {
            long begin = System.nanoTime();
            var rows = page(c, sql, parameters);
            long duration = System.nanoTime() - begin;
            if (!rows.equals(expected)) throw new IllegalStateException("Root page changed in the diagnostic.");
            if (index >= 0) samples.add(duration);
        }
        return new Trial(explain(c, profile, checkpoint, sql, parameters), samples);
    }

    private static List<RootSummary> page(Connection c, String sql, Object... parameters) throws SQLException {
        var rows = new ArrayList<RootSummary>();
        try (var q = prepare(c, sql, parameters); var r = q.executeQuery()) {
            while (r.next()) rows.add(new RootSummary(r.getString(1), r.getString(2), r.getString(3), r.getString(4)));
        }
        if (rows.size() != 26) throw new IllegalStateException("Incorrect root-page size.");
        return rows;
    }

    private static int ancestorRows(JsonObject plan) {
        if ("Recursive Union".equals(plan.get("Node Type").getAsString())) return plan.get("Actual Rows").getAsInt();
        if (plan.has("Plans")) {
            for (var node : plan.getAsJsonArray("Plans")) {
                int found = ancestorRows(node.getAsJsonObject());
                if (found > 0) return found;
            }
        }
        return 0;
    }

    private static void relationScans(JsonObject plan, String relation, List<Scan> scans) {
        if (plan.has("Relation Name") && relation.equals(plan.get("Relation Name").getAsString())) {
            scans.add(new Scan(plan.get("Node Type").getAsString(), plan.get("Actual Loops").getAsLong(),
                    plan.get("Actual Rows").getAsLong()));
        }
        if (plan.has("Plans")) {
            for (var node : plan.getAsJsonArray("Plans")) relationScans(node.getAsJsonObject(), relation, scans);
        }
    }
}
