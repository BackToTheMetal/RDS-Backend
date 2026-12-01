package testbed.server;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static testbed.server.Database.prepare;
import static testbed.shared.Wire.Page;

final class Inspector implements Inspection {
    private static final String EDIT_LOG = "working_copy_edit_log";
    private static final Set<String> OPERATIONS = Set.of("INSERT", "UPDATE", "DELETE");
    private static final Map<String, String> ROOT_DATA = Map.of(
            "repositories", "id", "branches", "repo_id,id", "commits", "repo_id,id",
            "root_versions", "repo_id,hash", "commit_roots", "repo_id,commit_id,root_id");
    private static final Map<String, String> BLOCK_DATA = Map.of(
            "repositories", "id", "branches", "repo_id,id", "commits", "repo_id,id",
            "commit_roots", "repo_id,commit_id,root_id",
            "block_versions", "repo_id,hash", "commit_blocks", "repo_id,commit_id,root_id,block_id");
    private final Database db;
    private final Map<String, String> data;
    private final Map<String, String> tableKeys;
    Inspector(Database db) {
        this.db = db;
        this.data = dataKeys(db);
        this.tableKeys = tableKeys(data);
    }

    private static Map<String, String> dataKeys(Database db) {
        var keys = new LinkedHashMap<>(db.blocks() ? BLOCK_DATA : ROOT_DATA);
        keys.put("root_catalogs", "repo_id,id");
        keys.put("root_catalog_entries", "repo_id,catalog_id,root_id");
        keys.put("commit_root_catalogs", "repo_id,commit_id");
        if (db.legacyValues()) keys.put("node_values", "repo_id,hash");
        return Map.copyOf(keys);
    }

    private static Map<String, String> tableKeys(Map<String, String> data) {
        Map<String, String> keys = new LinkedHashMap<>(data);
        for (String table : data.keySet()) keys.put("rec_" + table, "event_id");
        keys.put(EDIT_LOG, "epoch,batch_id");
        return Map.copyOf(keys);
    }

    @Override public List<Table> tables() {
        return db.read(c -> {
            Map<String, List<String>> columns = new LinkedHashMap<>();
            try (var query = prepare(c, """
                    SELECT table_name,column_name FROM information_schema.columns
                    WHERE table_schema = 'mpslab' ORDER BY table_name,ordinal_position
                    """); var rows = query.executeQuery()) {
                while (rows.next()) {
                    String table = rows.getString(1);
                    if (tableKeys.containsKey(table)) columns.computeIfAbsent(table, ignored -> new ArrayList<>()).add(rows.getString(2));
                }
            }
            List<Table> tables = new ArrayList<>();
            for (var entry : columns.entrySet()) {
                String table = entry.getKey();
                tables.add(new Table(table, table.startsWith("rec_"), entry.getValue(), keyColumns(table, null), foreignKeys(c, table),
                        EDIT_LOG.equals(table)));
            }
            return tables;
        });
    }

    private List<ForeignKey> foreignKeys(Connection c, String table) throws SQLException {
        Map<String, ForeignKey> relations = new LinkedHashMap<>();
        try (var keys = c.getMetaData().getImportedKeys(c.getCatalog(), "mpslab", table)) {
            while (keys.next()) {
                String target = keys.getString("PKTABLE_NAME");
                if (!"mpslab".equals(keys.getString("PKTABLE_SCHEM")) || !tableKeys.containsKey(target)) continue;
                var relation = relations.computeIfAbsent(keys.getString("FK_NAME"), ignored -> new ForeignKey(target, new ArrayList<>()));
                relation.columns().add(new KeyColumn(keys.getString("FKCOLUMN_NAME"), keys.getString("PKCOLUMN_NAME"), keys.getInt("KEY_SEQ")));
            }
        }
        for (var relation : relations.values()) relation.columns().sort(Comparator.comparingInt(KeyColumn::position));
        return List.copyOf(relations.values());
    }

    Page<JsonObject> rows(String table, JsonObject key, Sort sort, int offset, int limit) {
        List<String> columns = keyColumns(table, key);
        return db.read(c -> {
            validateSort(c, table, sort, false);
            return Page.of(liveRows(c, table, columns, key, sort, offset, limit + 1), offset, limit);
        });
    }

    @Override public Page<JsonObject> rows(String branch, String table, JsonObject key, Sort sort, int offset, int limit) {
        return rows(table, key, sort, offset, limit);
    }

    @Override public Page<TableRow> recordingRows(long id, String table, String operation, JsonObject key, Sort sort, int offset, int limit) {
        if (EDIT_LOG.equals(table)) throw Problem.missing("The edit log is available in live rows.");
        List<String> columns = keyColumns(table, key);
        boolean unchangedOnly = "UNCHANGED".equals(operation);
        boolean changedOnly = "CHANGED".equals(operation);
        if (operation != null && !unchangedOnly && !changedOnly && !OPERATIONS.contains(operation)) {
            throw new IllegalArgumentException("Unknown row operation.");
        }
        boolean includeLive = operation == null || unchangedOnly;
        return db.read(c -> {
            recording(c, id);
            validateSort(c, table, sort, true);
            if (!data.containsKey(table)) {
                if (!includeLive) return Page.of(List.of(), offset, limit);
                Sort liveSort = sort != null && sort.byChange() ? null : sort;
                var items = liveRows(c, table, columns, key, liveSort, offset, limit + 1).stream()
                        .map(row -> new TableRow(row, null)).toList();
                return Page.of(items, offset, limit);
            }
            List<Object> parameters = new ArrayList<>();
            List<String> sources = new ArrayList<>();
            if (!unchangedOnly) {
                sources.add(recordedKeys(table, columns, sort, id, changedOnly ? null : operation, key, parameters));
            }
            if (includeLive) {
                sources.add(unchangedKeys(table, columns, sort, id, key, parameters));
            }
            List<TableRow> items = mixedRows(c, table, columns, sort, String.join(" UNION ALL ", sources), parameters, key, offset, limit + 1);
            return Page.of(items, offset, limit);
        });
    }

    private static void validateSort(Connection c, String table, Sort sort, boolean recording) throws SQLException {
        if (sort == null || (recording && sort.byChange())) return;
        try (var query = prepare(c, """
                SELECT 1 FROM information_schema.columns
                WHERE table_schema = 'mpslab' AND table_name = ? AND column_name = ?
                """, table, sort.column()); var row = query.executeQuery()) {
            if (!row.next()) throw new IllegalArgumentException("Unknown sort column.");
        }
    }

    private static String recordedKeys(String table, List<String> keys, Sort sort, long recording,
                                       String operation, JsonObject key, List<Object> parameters) {
        var from = new StringBuilder(" FROM mpslab.rec_").append(table).append(" e")
                .append(" CROSS JOIN LATERAL jsonb_populate_record(NULL::mpslab.").append(table).append(", e.row_key) k");
        String select = "SELECT e.event_id, " + columns(keys, "k");
        if (sort != null) {
            String value = "e.operation";
            if (!sort.byChange()) {
                value = "k." + identifier(sort.column());
                if (!keys.contains(sort.column())) {
                    // Decode only the requested sort field. The full payload is fetched after paging.
                    from.append(" CROSS JOIN LATERAL jsonb_populate_record(NULL::mpslab.").append(table)
                            .append(", jsonb_build_object(?::text, coalesce(e.after_row, e.before_row) -> ?::text)) v");
                    parameters.add(sort.column());
                    parameters.add(sort.column());
                    value = "v." + identifier(sort.column());
                }
            }
            select += ", " + value + " AS sort_value";
        }
        return select + from + eventConditions(recording, operation, key, parameters);
    }

    private static String unchangedKeys(String table, List<String> keys, Sort sort, long recording,
                                        JsonObject key, List<Object> parameters) {
        String select = "SELECT NULL::bigint AS event_id, " + columns(keys, "t");
        if (sort != null) {
            String value = sort.byChange() ? "'UNCHANGED'::text" : "t." + identifier(sort.column());
            select += ", " + value + " AS sort_value";
        }
        var source = "mpslab.rec_" + table;
        String from = " FROM mpslab." + table + " t" + matchKey(table, keys, key, parameters);
        parameters.add(recording);
        parameters.add(recording);
        return select + from + """
                 WHERE NOT EXISTS (
                     SELECT 1 FROM (
                         SELECT row_key FROM %s WHERE recording_id = ?
                         UNION ALL
                         SELECT %s FROM %s WHERE recording_id = ? AND operation = 'UPDATE'
                     ) touched WHERE touched.row_key = %s
                 )
                """.formatted(source, rowKey(keys, column -> "before_row -> '" + column + "'"), source, rowKey(keys, column -> "t." + column));
    }

    private static List<TableRow> mixedRows(Connection c, String table, List<String> keys, Sort sort, String candidates,
                                            List<Object> parameters, JsonObject key, int offset, int limit) throws SQLException {
        String sql = """
                WITH selected AS (
                    SELECT * FROM (%s) candidates
                    ORDER BY %s LIMIT ? OFFSET ?
                )
                SELECT CASE WHEN p.event_id IS NULL THEN to_jsonb(t) END,
                       e.event_id, e.operation, e.row_key, e.before_row, e.after_row, e.transaction_id
                FROM selected p
                LEFT JOIN mpslab.rec_%s e ON e.event_id = p.event_id
                LEFT JOIN mpslab.%s t ON p.event_id IS NULL AND %s
                ORDER BY %s
                """.formatted(candidates, mixedOrder(keys, sort, "candidates"), table, table,
                equalKeys(keys, "t", "p"), mixedOrder(keys, sort, "p"));
        parameters.add(limit);
        parameters.add(offset);
        try (var query = prepare(c, sql, parameters.toArray()); var rows = query.executeQuery()) {
            List<TableRow> items = new ArrayList<>();
            while (rows.next()) {
                Long event = rows.getObject(2, Long.class);
                if (event == null) {
                    items.add(new TableRow(object(rows, 1), null));
                } else {
                    items.add(new TableRow(null, new Event(event, table, rows.getString(3),
                            object(rows, 4), object(rows, 5), object(rows, 6), rows.getString(7))));
                }
            }
            return items;
        } catch (SQLException failure) {
            throw explainKeyFailure(key, failure);
        }
    }

    private static String mixedOrder(List<String> keys, Sort sort, String alias) {
        String primary = columns(keys, alias) + ", " + alias + ".event_id";
        return sort == null ? primary : sortOrder(sort, alias + ".sort_value") + ", " + primary;
    }

    private static String sortOrder(Sort sort, String expression) {
        return expression + (sort.descending() ? " DESC NULLS LAST" : " ASC NULLS LAST");
    }

    private List<String> keyColumns(String table, JsonObject key) {
        String definition = table == null ? null : tableKeys.get(table);
        if (definition == null) throw Problem.missing("Table was not found.");
        List<String> columns = List.of(definition.split(","));
        if (key != null && (!key.keySet().equals(Set.copyOf(columns))
                || key.entrySet().stream().anyMatch(field -> !field.getValue().isJsonPrimitive()))) {
            throw new IllegalArgumentException("Supply every primary key column for the referenced row.");
        }
        return columns;
    }

    private static List<JsonObject> liveRows(Connection c, String table, List<String> keys, JsonObject key,
                                            Sort sort, int offset, int limit) throws SQLException {
        List<Object> parameters = new ArrayList<>();
        String order = columns(keys, "t");
        if (sort != null) order = sortOrder(sort, "t." + identifier(sort.column())) + ", " + order;
        String sql = "SELECT to_jsonb(t) FROM mpslab." + table + " t" + matchKey(table, keys, key, parameters)
                + " ORDER BY " + order + " LIMIT ? OFFSET ?";
        parameters.add(limit);
        parameters.add(offset);
        try (var query = prepare(c, sql, parameters.toArray()); var rows = query.executeQuery()) {
            List<JsonObject> items = new ArrayList<>();
            while (rows.next()) items.add(object(rows, 1));
            return items;
        } catch (SQLException failure) {
            throw explainKeyFailure(key, failure);
        }
    }

    private static SQLException explainKeyFailure(JsonObject key, SQLException failure) {
        if (key != null && failure.getSQLState() != null && failure.getSQLState().startsWith("22")) {
            throw new IllegalArgumentException("Invalid key value for the referenced row.", failure);
        }
        return failure;
    }

    private static String matchKey(String table, List<String> keys, JsonObject key, List<Object> parameters) {
        if (key == null) return "";
        parameters.add(key.toString());
        return " JOIN jsonb_populate_record(NULL::mpslab." + table + ", ?::jsonb) matched ON " + equalKeys(keys, "t", "matched");
    }

    private static String columns(List<String> keys, String alias) {
        return keys.stream().map(key -> alias + "." + key).collect(Collectors.joining(", "));
    }

    private static String equalKeys(List<String> keys, String left, String right) {
        return keys.stream().map(key -> left + "." + key + " = " + right + "." + key).collect(Collectors.joining(" AND "));
    }

    private static String identifier(String column) {
        return "\"" + column.replace("\"", "\"\"") + "\"";
    }

    private static String rowKey(List<String> columns, Function<String, String> value) {
        return "jsonb_build_object(" + columns.stream().map(column -> "'" + column + "', " + value.apply(column)).collect(Collectors.joining(", ")) + ")";
    }

    @Override public Page<Recording> recordings(int offset, int limit) {
        return db.read(c -> {
            try (var query = prepare(c, "SELECT id,state,started_at,stopped_at FROM mpslab.recordings ORDER BY id DESC LIMIT ? OFFSET ?", limit + 1, offset);
                 var rows = query.executeQuery()) {
                List<Recording> items = new ArrayList<>();
                while (rows.next()) items.add(recording(rows));
                return Page.of(items, offset, limit);
            }
        });
    }

    @Override public Recording active() {
        return db.read(c -> {
            try (var query = prepare(c, "SELECT id,state,started_at,stopped_at FROM mpslab.recordings WHERE state = 'ACTIVE'"); var row = query.executeQuery()) {
                return row.next() ? recording(row) : null;
            }
        });
    }

    @Override public Recording start(String branch) { return start(); }

    Recording start() {
        return db.write(c -> {
            if (lockControl(c) != null) throw Problem.conflict("A recording session is already active.");
            try (var query = prepare(c, "INSERT INTO mpslab.recordings(state) VALUES ('ACTIVE') RETURNING id,state,started_at,stopped_at");
                 var row = query.executeQuery()) {
                row.next();
                Recording session = recording(row);
                setActive(c, session.id());
                return session;
            }
        });
    }

    @Override public Recording stop(long id) {
        return db.write(c -> {
            if (!Long.valueOf(id).equals(lockControl(c))) throw Problem.conflict("This recording is no longer active.");
            try (var query = prepare(c, """
                    UPDATE mpslab.recordings SET state = 'NOT ACTIVE', stopped_at = clock_timestamp()
                    WHERE id = ? RETURNING id,state,started_at,stopped_at
                    """, id); var row = query.executeQuery()) {
                row.next();
                Recording session = recording(row);
                setActive(c, null);
                return session;
            }
        });
    }

    @Override public Recording recording(long id) { return db.read(c -> recording(c, id)); }

    static void clearRecordings(Connection c, Database db) throws SQLException {
        lockControl(c);
        setActive(c, null);
        var tables = dataKeys(db).keySet().stream().sorted().map(table -> "mpslab.rec_" + table).toList();
        try (var statement = c.createStatement()) {
            // The reset holds the table locks until commit, including while the guards are temporarily disabled.
            for (String table : tables) statement.execute("ALTER TABLE " + table + " DISABLE TRIGGER preserve_recorded_rows");
            statement.execute("TRUNCATE TABLE " + String.join(", ", tables));
            for (String table : tables) statement.execute("ALTER TABLE " + table + " ENABLE TRIGGER preserve_recorded_rows");
            statement.executeUpdate("DELETE FROM mpslab.recordings");
        }
    }

    @Override public Page<Event> events(long id, String table, String operation, int offset, int limit) {
        if (table != null && !data.containsKey(table)) throw Problem.missing("Data table was not found.");
        if (operation != null && !OPERATIONS.contains(operation)) throw new IllegalArgumentException("Unknown row operation.");
        return db.read(c -> {
            recording(c, id);
            var watched = table == null ? data.keySet().stream().sorted().toList() : List.of(table);
            List<Object> parameters = new ArrayList<>();
            List<String> queries = new ArrayList<>();
            for (String name : watched) queries.add(recordingEvents(name, id, operation, parameters));
            return Page.of(eventPage(c, String.join(" UNION ALL ", queries), parameters, offset, limit + 1), offset, limit);
        });
    }

    private static String recordingEvents(String table, long id, String operation, List<Object> parameters) {
        return "SELECT event_id,'" + table + "',operation,row_key,before_row,after_row,transaction_id FROM mpslab.rec_"
                + table + eventConditions(id, operation, null, parameters);
    }

    private static String eventConditions(long id, String operation, JsonObject key, List<Object> parameters) {
        var sql = new StringBuilder(" WHERE recording_id = ?");
        parameters.add(id);
        if (operation != null) {
            sql.append(" AND operation = ?");
            parameters.add(operation);
        }
        if (key != null) {
            sql.append(" AND (row_key = ?::jsonb OR (operation = 'UPDATE' AND before_row @> ?::jsonb))");
            parameters.add(key.toString());
            parameters.add(key.toString());
        }
        return sql.toString();
    }

    private static List<Event> eventPage(Connection c, String sql, List<Object> parameters, int offset, int limit) throws SQLException {
        List<Object> arguments = new ArrayList<>(parameters);
        arguments.add(limit);
        arguments.add(offset);
        try (var query = prepare(c, sql + " ORDER BY event_id LIMIT ? OFFSET ?", arguments.toArray()); var rows = query.executeQuery()) {
            List<Event> events = new ArrayList<>();
            while (rows.next()) events.add(new Event(rows.getLong(1), rows.getString(2), rows.getString(3), object(rows, 4),
                    object(rows, 5), object(rows, 6), rows.getString(7)));
            return events;
        }
    }

    @Override public List<Count> counts(long id) {
        return db.read(c -> {
            recording(c, id);
            List<Count> counts = new ArrayList<>();
            for (String table : data.keySet().stream().sorted().toList()) {
                try (var query = prepare(c, "SELECT operation,count(*) FROM mpslab.rec_" + table + " WHERE recording_id = ? GROUP BY operation ORDER BY operation", id);
                     var rows = query.executeQuery()) {
                    while (rows.next()) counts.add(new Count(table, rows.getString(1), rows.getLong(2)));
                }
            }
            return counts;
        });
    }

    private static Long lockControl(Connection c) throws SQLException {
        try (var query = prepare(c, "SELECT active_id FROM mpslab.recording_control WHERE singleton FOR UPDATE"); var row = query.executeQuery()) {
            row.next();
            return row.getObject(1, Long.class);
        }
    }
    private static void setActive(Connection c, Long id) throws SQLException {
        try (var query = prepare(c, "UPDATE mpslab.recording_control SET active_id = ? WHERE singleton", id)) { query.executeUpdate(); }
    }
    private static Recording recording(Connection c, long id) throws SQLException {
        try (var query = prepare(c, "SELECT id,state,started_at,stopped_at FROM mpslab.recordings WHERE id = ?", id); var row = query.executeQuery()) {
            if (!row.next()) throw Problem.missing("Recording was not found.");
            return recording(row);
        }
    }
    private static Recording recording(ResultSet row) throws SQLException {
        var stopped = row.getObject(4, java.time.OffsetDateTime.class);
        return new Recording(row.getLong(1), row.getString(2), row.getObject(3, java.time.OffsetDateTime.class).toInstant().toString(),
                stopped == null ? null : stopped.toInstant().toString());
    }
    private static JsonObject object(ResultSet row, int index) throws SQLException {
        String value = row.getString(index);
        return value == null ? null : JsonParser.parseString(value).getAsJsonObject();
    }
}
