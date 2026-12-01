package testbed.server;

import com.zaxxer.hikari.HikariDataSource;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static testbed.server.Database.prepare;

final class DoltDatabase implements AutoCloseable {
    static final String MAIN = "main";
    static final String AUTHOR = "MPS Testbed <testbed@local>";
    static final String RECORDINGS = "testbed_recordings";
    static final String LEGACY_VALUES = "node_values";
    static final String EDIT_LOG = "working_copy_edit_log";
    private static final String RETIRED_LOCATIONS = "node_locations";
    private static final List<String> ROOT_TABLES = List.of("repositories", "roots");
    private static final List<String> BLOCK_TABLES = List.of("repositories", "roots", "node_blocks");
    private final HikariDataSource pool;
    private final String name;
    private final boolean blocks;

    @FunctionalInterface interface Work<T> { T run(Connection c) throws SQLException; }
    @FunctionalInterface interface Row<T> { T read(ResultSet row) throws SQLException; }

    DoltDatabase(String url, String user, String password, String name, boolean blocks) {
        if (!name.matches("[a-zA-Z][a-zA-Z0-9_]{0,47}")) throw new IllegalArgumentException("Invalid Dolt database name.");
        pool = JdbcPool.create("dolt", url, user, password);
        this.name = name;
        this.blocks = blocks;
    }

    List<String> dataTables() { return blocks ? BLOCK_TABLES : ROOT_TABLES; }
    boolean tracksTable(String table) { return dataTables().contains(table) || (blocks && LEGACY_VALUES.equals(table)); }

    private Set<String> tables(boolean legacy) {
        var tables = new HashSet<>(dataTables());
        tables.add(RECORDINGS);
        tables.add(EDIT_LOG);
        if (blocks && legacy) tables.add(LEGACY_VALUES);
        return tables;
    }

    static boolean legacyValues(Connection c, String revision) throws SQLException {
        var tables = revision == null ? rows(c, "SHOW TABLES", r -> r.getString(1))
                : rows(c, "SHOW TABLES AS OF ?", r -> r.getString(1), revision);
        return tables.contains(LEGACY_VALUES);
    }

    <T> T read(Work<T> work) {
        return connect(c -> {
            use(c, MAIN);
            return transaction(c, work);
        });
    }
    <T> T write(Work<T> work) { return locked(c -> { use(c, MAIN); return work.run(c); }); }

    @Override public void close() { pool.close(); }

    private <T> T connect(Work<T> work) {
        try (Connection c = JdbcPool.borrow(pool)) {
            try {
                execute(c, "SET SESSION time_zone = '+00:00'");
                execute(c, "SET SESSION dolt_transaction_commit = 0");
                return work.run(c);
            } catch (SQLException | RuntimeException | Error failure) {
                // Dolt transactions and named locks are managed with SQL. Close failed sessions.
                pool.evictConnection(c);
                throw failure;
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("Dolt operation failed: " + failure.getMessage(), failure);
        }
    }

    private <T> T locked(Work<T> work) {
        return connect(c -> {
            String lock = "mps_testbed_" + name;
            if (!Integer.valueOf(1).equals(first(c, "SELECT GET_LOCK(?, 15)", r -> r.getInt(1), lock))) {
                throw Problem.conflict("The Dolt experiment is busy. Retry shortly.");
            }
            T result = work.run(c);
            if (!Integer.valueOf(1).equals(first(c, "SELECT RELEASE_LOCK(?)", r -> r.getInt(1), lock))) {
                throw new SQLException("The Dolt write lock could not be released.");
            }
            return result;
        });
    }

    void use(Connection c, String branch) throws SQLException {
        execute(c, "USE " + identifier(name + "/" + branch));
    }

    void migrate() {
        locked(c -> { migrate(c); return null; });
    }

    private void migrate(Connection c) throws SQLException {
        execute(c, "CREATE DATABASE IF NOT EXISTS " + identifier(name));
        use(c, MAIN);
        var tables = Set.copyOf(rows(c, "SHOW TABLES", r -> r.getString(1)));
        var supported = tables(true);
        if (blocks) supported.add(RETIRED_LOCATIONS);
        if (!supported.containsAll(tables)) throw wrongDatabase();
        var committed = Set.copyOf(rows(c, "SHOW TABLES AS OF 'HEAD'", r -> r.getString(1)));
        if (committed.containsAll(List.of("repositories", "roots"))) {
            boolean legacy = committed.contains(LEGACY_VALUES);
            var working = tables(legacy);
            if (blocks && committed.contains(RETIRED_LOCATIONS)) working.add(RETIRED_LOCATIONS);
            if (!tables.contains(EDIT_LOG)) working.remove(EDIT_LOG);
            if (!working.equals(tables) || !owned(c)) throw wrongDatabase();
            working.remove(RECORDINGS);
            working.remove(EDIT_LOG);
            if (!working.equals(committed)) throw wrongDatabase();
            if (blocks) migrateBlockBranches(c);
            if (legacy && clean(c) && !legacyHistory(c)) {
                transaction(c, tx -> {
                    if (!clean(tx) || first(tx, "SELECT 1 FROM node_values LIMIT 1", r -> r.getInt(1)) != null) return null;
                    execute(tx, "DROP TABLE node_values");
                    stage(tx, List.of(LEGACY_VALUES));
                    return version(tx, "Remove unused node_values table");
                });
            }
            migrateEditLog(c);
            return;
        }
        if (tables.contains(RETIRED_LOCATIONS)) throw wrongDatabase();
        if (tables.contains("roots")) {
            boolean hasTree = !rows(c, "SHOW COLUMNS FROM roots LIKE 'tree'", r -> r.getString(1)).isEmpty();
            if (hasTree == blocks) throw wrongDatabase();
        }
        execute(c, """
                CREATE TABLE IF NOT EXISTS repositories (
                    id CHAR(36) PRIMARY KEY,
                    name VARCHAR(255) NOT NULL UNIQUE,
                    model_ref TEXT NOT NULL,
                    base_hash CHAR(32) NOT NULL
                ) COLLATE utf8mb4_bin
                """);
        execute(c, """
                CREATE TABLE IF NOT EXISTS roots (
                    repo_id CHAR(36) NOT NULL,
                    root_id VARCHAR(255) NOT NULL,
                    folder TEXT NOT NULL,
                    label TEXT NOT NULL,
                    concept TEXT NOT NULL,
                    %s
                    PRIMARY KEY (repo_id, root_id),
                    FOREIGN KEY (repo_id) REFERENCES repositories (id)
                ) COLLATE utf8mb4_bin
                """.formatted(blocks ? "" : "tree JSON NOT NULL,"));
        if (blocks) createBlockTables(c);
        execute(c, "INSERT IGNORE INTO dolt_ignore (pattern, ignored) VALUES (?, true), (?, true)", RECORDINGS, EDIT_LOG);
        execute(c, """
                CREATE TABLE IF NOT EXISTS testbed_recordings (
                    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                    branch VARCHAR(120) NOT NULL,
                    start_head CHAR(32) NOT NULL,
                    stop_head CHAR(32),
                    started_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
                    stopped_at DATETIME(6)
                ) COLLATE utf8mb4_bin
                """);
        var schema = new ArrayList<>(dataTables());
        if (blocks && tables.contains(LEGACY_VALUES)) schema.add(LEGACY_VALUES);
        schema.add("dolt_ignore");
        stage(c, schema);
        version(c, "Create MPS testbed schema");
        createEditLog(c);
    }

    private void migrateEditLog(Connection c) throws SQLException {
        if (!ignored(c, EDIT_LOG)) {
            transaction(c, tx -> {
                requireClean(tx);
                execute(tx, "INSERT INTO dolt_ignore (pattern, ignored) VALUES (?, true) ON DUPLICATE KEY UPDATE ignored = true", EDIT_LOG);
                stage(tx, List.of("dolt_ignore"));
                return version(tx, "Keep the working-copy edit log outside Dolt history");
            });
        }
        createEditLog(c);
    }

    private static void createEditLog(Connection c) throws SQLException {
        // All branches append to the ignored table on main through write().
        execute(c, """
                CREATE TABLE IF NOT EXISTS working_copy_edit_log (
                    repo_id CHAR(36) NOT NULL,
                    branch_id VARCHAR(120) NOT NULL,
                    base_head CHAR(32) NOT NULL,
                    epoch CHAR(36) NOT NULL,
                    batch_id CHAR(36) NOT NULL,
                    base_revision BIGINT NOT NULL,
                    recorded_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
                    submitted_edits JSON NOT NULL,
                    applied_edits JSON NOT NULL,
                    PRIMARY KEY (epoch, batch_id),
                    INDEX working_copy_edit_log_branch_time (repo_id, branch_id, recorded_at)
                ) COLLATE utf8mb4_bin
                """);
    }

    private static void createBlockTables(Connection c) throws SQLException {
        execute(c, """
                CREATE TABLE IF NOT EXISTS node_blocks (
                    repo_id CHAR(36) NOT NULL,
                    root_id VARCHAR(255) NOT NULL,
                    block_id VARCHAR(255) NOT NULL,
                    payload JSON NOT NULL,
                    PRIMARY KEY (repo_id, root_id, block_id),
                    FOREIGN KEY (repo_id, root_id) REFERENCES roots (repo_id, root_id) ON DELETE CASCADE
                ) COLLATE utf8mb4_bin
                """);
    }

    private void migrateBlockBranches(Connection c) throws SQLException {
        var branches = rows(c, "SELECT name FROM dolt_branches ORDER BY name", r -> r.getString(1));
        try {
            for (String branch : branches) {
                use(c, branch);
                migrateBlockBranch(c);
            }
        } finally {
            use(c, MAIN);
        }
    }

    String migrateBlockBranch(Connection c) throws SQLException {
        if (!rows(c, "SHOW TABLES AS OF 'HEAD'", r -> r.getString(1)).contains(RETIRED_LOCATIONS)) return null;
        return transaction(c, tx -> {
            requireClean(tx);
            dropRetiredLocations(tx);
            return version(tx, "Remove redundant node_locations table");
        });
    }

    boolean dropRetiredLocations(Connection c) throws SQLException {
        if (!blocks || !rows(c, "SHOW TABLES", r -> r.getString(1)).contains(RETIRED_LOCATIONS)) return false;
        var dependencies = rows(c, """
                SELECT DISTINCT CONSTRAINT_NAME FROM information_schema.KEY_COLUMN_USAGE
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND REFERENCED_TABLE_NAME = ?
                """, r -> r.getString(1), LEGACY_VALUES, RETIRED_LOCATIONS);
        for (String key : dependencies) execute(c, "ALTER TABLE node_values DROP FOREIGN KEY " + identifier(key));
        if (!dependencies.isEmpty()) {
            execute(c, """
                    ALTER TABLE node_values ADD CONSTRAINT node_values_root
                    FOREIGN KEY (repo_id, root_id) REFERENCES roots (repo_id, root_id) ON DELETE CASCADE
                    """);
        }
        execute(c, "DROP TABLE " + identifier(RETIRED_LOCATIONS));
        stage(c, dependencies.isEmpty() ? List.of(RETIRED_LOCATIONS) : List.of(RETIRED_LOCATIONS, LEGACY_VALUES));
        return true;
    }

    private boolean legacyHistory(Connection c) throws SQLException {
        var refs = rows(c, "SELECT name FROM dolt_branches UNION SELECT tag_hash FROM dolt_tags", r -> r.getString(1));
        try {
            for (String ref : refs) {
                use(c, ref);
                if (legacyValues(c, null) && (first(c, "SELECT 1 FROM node_values LIMIT 1", r -> r.getInt(1)) != null
                        || first(c, "SELECT 1 FROM dolt_history_node_values LIMIT 1", r -> r.getInt(1)) != null)) return true;
            }
            return false;
        } finally {
            use(c, MAIN);
        }
    }

    private static IllegalStateException wrongDatabase() {
        return new IllegalStateException("Choose a dedicated Dolt database with the matching storage layout.");
    }

    boolean stageChanges(Connection c) throws SQLException {
        var changes = rows(c, "SELECT DISTINCT table_name FROM dolt_status ORDER BY table_name", r -> r.getString(1)).stream()
                .filter(this::tracksTable).toList();
        if (changes.isEmpty()) return false;
        stage(c, changes);
        return true;
    }

    private static void stage(Connection c, List<String> tables) throws SQLException {
        String parameters = tables.stream().map(table -> "?").collect(Collectors.joining(", "));
        execute(c, "CALL DOLT_ADD(" + parameters + ")", tables.toArray());
    }

    int clear() {
        return locked(c -> {
            use(c, MAIN);
            var actual = Set.copyOf(rows(c, "SHOW TABLES", r -> r.getString(1)));
            if (!owned(c) || !tables(actual.contains(LEGACY_VALUES)).equals(actual)) {
                throw Problem.conflict("This database is not a dedicated MPS testbed database.");
            }
            int deleted = first(c, "SELECT COUNT(*) FROM repositories", r -> r.getInt(1));
            execute(c, "DROP DATABASE " + identifier(name));
            migrate(c);
            return deleted;
        });
    }

    private static boolean owned(Connection c) throws SQLException {
        return ignored(c, RECORDINGS);
    }

    private static boolean ignored(Connection c, String table) throws SQLException {
        return Boolean.TRUE.equals(first(c, "SELECT ignored FROM dolt_ignore AS OF 'HEAD' WHERE pattern = ?",
                r -> r.getBoolean(1), table));
    }

    static <T> T transaction(Connection c, Work<T> work) throws SQLException {
        execute(c, "START TRANSACTION");
        try {
            T result = work.run(c);
            execute(c, "COMMIT");
            return result;
        } catch (SQLException | RuntimeException failure) {
            try { execute(c, "ROLLBACK"); } catch (SQLException rollback) { failure.addSuppressed(rollback); }
            throw failure;
        }
    }

    static void requireClean(Connection c) throws SQLException {
        if (!clean(c)) {
            throw Problem.conflict("The Dolt branch has uncommitted SQL changes. Commit or discard them in Dolt and retry.");
        }
    }

    private static boolean clean(Connection c) throws SQLException {
        return first(c, "SELECT 1 FROM dolt_status LIMIT 1", r -> r.getInt(1)) == null
                && !Boolean.TRUE.equals(first(c, "SELECT is_merging FROM dolt_merge_status", r -> r.getBoolean(1)));
    }

    static String version(Connection c, String message) throws SQLException {
        return first(c, "CALL DOLT_COMMIT('-m', ?, '--author', ?)", r -> r.getString(1), message, AUTHOR);
    }

    static String identifier(String name) { return "`" + name.replace("`", "``") + "`"; }

    static String branchHead(Connection c, String branch) throws SQLException {
        String hash = first(c, "SELECT hash FROM dolt_branches WHERE name = ?", r -> r.getString(1), branch);
        if (hash == null) throw Problem.missing("Branch was not found.");
        return hash;
    }

    static void execute(Connection c, String sql, Object... args) throws SQLException {
        try (var statement = prepare(c, sql, args)) { statement.execute(); }
    }

    static <T> List<T> rows(Connection c, String sql, Row<T> mapper, Object... args) throws SQLException {
        try (var statement = prepare(c, sql, args); var rs = statement.executeQuery()) {
            var items = new ArrayList<T>();
            while (rs.next()) items.add(mapper.read(rs));
            return items;
        }
    }

    static <T> T first(Connection c, String sql, Row<T> mapper, Object... args) throws SQLException {
        try (var statement = prepare(c, sql, args); var rs = statement.executeQuery()) {
            return rs.next() ? mapper.read(rs) : null;
        }
    }
}
