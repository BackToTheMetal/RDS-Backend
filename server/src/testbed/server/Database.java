package testbed.server;

import com.zaxxer.hikari.HikariDataSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

final class Database implements AutoCloseable {
    private final HikariDataSource pool;
    private final boolean blocks;
    private boolean legacyValues;

    Database(String url, String user, String password) {
        this(url, user, password, false);
    }

    Database(String url, String user, String password, boolean blocks) {
        pool = JdbcPool.create("postgres", url, user, password);
        this.blocks = blocks;
    }

    boolean blocks() { return blocks; }
    boolean legacyValues() { return legacyValues; }

    Connection open() throws SQLException { return JdbcPool.borrow(pool); }
    @Override public void close() { pool.close(); }

    interface Transaction<T> { T run(Connection connection) throws SQLException; }

    <T> T read(Transaction<T> action) { return transaction(true, action); }
    <T> T write(Transaction<T> action) { return transaction(false, action); }

    <T> T writeRepository(Transaction<T> action) {
        return write(connection -> {
            // Reset locks this row before touching repository rows. Take the locks in the same order.
            try (var lock = prepare(connection, "SELECT active_id FROM mpslab.recording_control WHERE singleton FOR SHARE")) {
                lock.execute();
            }
            return action.run(connection);
        });
    }

    private <T> T transaction(boolean readOnly, Transaction<T> action) {
        try (var connection = open()) {
            connection.setReadOnly(readOnly);
            // Block snapshots assemble root metadata and block payloads with separate queries.
            if (readOnly && blocks) connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            connection.setAutoCommit(false);
            try {
                T result = action.run(connection);
                connection.commit();
                return result;
            } catch (RuntimeException | SQLException | Error failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollback) {
                    failure.addSuppressed(rollback);
                    pool.evictConnection(connection);
                }
                throw failure;
            }
        } catch (SQLException e) {
            if ("23505".equals(e.getSQLState())) throw Problem.conflict("An item with that name or ID already exists.");
            if ("23503".equals(e.getSQLState())) throw Problem.conflict("The selected database revision changed. Refresh and retry.");
            throw new IllegalStateException("PostgreSQL operation failed: " + e.getMessage(), e);
        }
    }

    void migrate() {
        String roots = "V001__repository.sql";
        String pages = "V001__block_repository.sql";
        String storage = blocks ? pages : roots;
        var migrations = new ArrayList<>(List.of(storage, "V002__recording.sql", "V003__append_only_recordings.sql"));
        if (blocks) migrations.add("V004__remove_unused_node_values.sql");
        migrations.add("V005__root_catalogs.sql");
        if (blocks) migrations.addAll(List.of("V006__remove_node_locations.sql", "V007__remove_block_anchors.sql",
                "V008__index_block_payload_references.sql"));
        migrations.add("V009__working_copy_edit_log.sql");
        if (!blocks) migrations.add("V010__whole_root_merge.sql");
        legacyValues = write(connection -> {
            try (var statement = connection.createStatement()) {
                statement.execute("SELECT pg_advisory_xact_lock(673195, 1)");
                statement.execute("CREATE SCHEMA IF NOT EXISTS mpslab");
                statement.execute("""
                        CREATE TABLE IF NOT EXISTS mpslab.schema_migrations (
                            version text PRIMARY KEY, applied_at timestamptz NOT NULL DEFAULT clock_timestamp()
                        )
                        """);
                if (applied(connection, blocks ? roots : pages)) {
                    throw new IllegalStateException("Configure a dedicated PostgreSQL database for each storage experiment.");
                }
                for (String file : migrations) {
                    if (applied(connection, file)) continue;
                    if (file.equals(storage)) statement.execute(resource("/migrations/repository_common.sql"));
                    statement.execute(resource("/migrations/" + file));
                    try (var insert = prepare(connection, "INSERT INTO mpslab.schema_migrations(version) VALUES (?)", file)) {
                        insert.executeUpdate();
                    }
                }
            }
            if (!blocks) return false;
            try (var query = prepare(connection, "SELECT to_regclass('mpslab.node_values') IS NOT NULL");
                 var result = query.executeQuery()) {
                result.next();
                return result.getBoolean(1);
            }
        });
    }

    private static boolean applied(Connection c, String version) throws SQLException {
        try (var query = prepare(c, "SELECT 1 FROM mpslab.schema_migrations WHERE version = ?", version);
             var result = query.executeQuery()) {
            return result.next();
        }
    }

    static PreparedStatement prepare(Connection connection, String sql, Object... parameters) throws SQLException {
        var statement = connection.prepareStatement(sql);
        for (int i = 0; i < parameters.length; i++) statement.setObject(i + 1, parameters[i]);
        return statement;
    }

    static String resource(String name) {
        try (var stream = Database.class.getResourceAsStream(name)) {
            if (stream == null) throw new IllegalStateException("Missing bundled resource " + name);
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Could not read " + name, e);
        }
    }
}
