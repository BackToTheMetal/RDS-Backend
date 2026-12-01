package testbed.server;

import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static testbed.server.Database.prepare;
import static testbed.server.DoltDatabase.*;
import static testbed.shared.Wire.JSON;
import static testbed.shared.Wire.Page;

final class DoltInspector implements Inspection {
    private static final Map<String, List<String>> BASE_KEYS = Map.of(
            "repositories", List.of("id"), "roots", List.of("repo_id", "root_id"),
            "dolt_branches", List.of("name"), "dolt_commits", List.of("commit_hash"),
            "dolt_commit_ancestors", List.of("commit_hash", "parent_index"), EDIT_LOG, List.of("epoch", "batch_id"));
    private static final Set<String> OPERATIONS = Set.of("INSERT", "UPDATE", "DELETE");
    private static final Set<String> JSON_COLUMNS = Set.of("tree", "payload", "properties", "submitted_edits", "applied_edits");
    private static final String SESSIONS = "SELECT id, branch, start_head, stop_head, started_at, stopped_at FROM " + RECORDINGS;

    private record Session(Recording info, String start, String stop) {}
    private record Revision(String hash, String parent) {}
    private record Cached(String start, String end, List<Event> events) {}
    private final DoltDatabase db;
    private final Map<String, List<String>> keys;
    private volatile Cached cached;

    DoltInspector(DoltDatabase db) {
        this.db = db;
        var tables = new LinkedHashMap<>(BASE_KEYS);
        if (db.dataTables().contains("node_blocks")) {
            tables.put("node_blocks", List.of("repo_id", "root_id", "block_id"));
            tables.put(LEGACY_VALUES, List.of("repo_id", "root_id", "node_id"));
        }
        this.keys = Map.copyOf(tables);
    }

    @Override public List<Table> tables() {
        return db.read(c -> {
            var tables = new ArrayList<Table>();
            for (var name : keys.keySet().stream().sorted().toList()) {
                if (!LEGACY_VALUES.equals(name) || legacyValues(c, null)) tables.add(table(c, name, null));
            }
            return tables;
        });
    }

    @Override public List<String> branches() {
        return db.read(c -> DoltDatabase.rows(c, "SELECT name FROM dolt_branches ORDER BY name", r -> r.getString(1)));
    }

    @Override public Page<JsonObject> rows(String branch, String name, JsonObject key, Sort sort, int offset, int limit) {
        return db.read(c -> {
            String head = EDIT_LOG.equals(name) ? null : branchHead(c, branch == null ? MAIN : branch);
            var table = table(c, name, head);
            validate(table, key, sort, false);
            return Page.of(liveRows(c, table, head, key, sort, offset, limit + 1), offset, limit);
        });
    }

    private Table table(Connection c, String name, String revision) throws SQLException {
        if (name == null || !keys.containsKey(name)) throw Problem.missing("Table was not found.");
        boolean legacy = LEGACY_VALUES.equals(name);
        if (legacy && !legacyValues(c, revision)) throw Problem.missing("Table was not found.");
        boolean historical = legacy && revision != null;
        String sql = "SELECT * FROM " + identifier(name) + (historical ? " AS OF ?" : "") + " LIMIT 0";
        try (var query = prepare(c, sql, historical ? new Object[]{revision} : new Object[0]);
             var rs = query.executeQuery()) {
            var metadata = rs.getMetaData();
            var columns = new ArrayList<String>();
            for (int i = 1; i <= metadata.getColumnCount(); i++) columns.add(metadata.getColumnLabel(i));
            var links = switch (name) {
                case "roots" -> List.of(link("repo_id", "repositories", "id"));
                case "node_blocks" -> List.of(composite("roots", "repo_id", "root_id"));
                case LEGACY_VALUES -> List.of(composite("roots", "repo_id", "root_id"));
                case "repositories" -> List.of(link("base_hash", "dolt_commits", "commit_hash"));
                case "dolt_branches" -> List.of(link("hash", "dolt_commits", "commit_hash"));
                case "dolt_commit_ancestors" -> List.of(link("commit_hash", "dolt_commits", "commit_hash"),
                        link("parent_hash", "dolt_commits", "commit_hash"));
                default -> List.<ForeignKey>of();
            };
            return new Table(name, false, columns, keys.get(name), links, EDIT_LOG.equals(name));
        }
    }

    private static ForeignKey link(String column, String target, String targetColumn) {
        return new ForeignKey(target, List.of(new KeyColumn(column, targetColumn, 1)));
    }

    private static ForeignKey composite(String target, String... columns) {
        var keys = new ArrayList<KeyColumn>();
        for (int index = 0; index < columns.length; index++) {
            keys.add(new KeyColumn(columns[index], columns[index], index + 1));
        }
        return new ForeignKey(target, keys);
    }

    private static void validate(Table table, JsonObject key, Sort sort, boolean recording) {
        if (key != null && (!key.keySet().equals(Set.copyOf(table.primaryKey()))
                || key.entrySet().stream().anyMatch(field -> !field.getValue().isJsonPrimitive()))) {
            throw new IllegalArgumentException("Supply every primary key column for the referenced row.");
        }
        if (sort != null && !(recording && sort.byChange()) && !table.columns().contains(sort.column())) {
            throw new IllegalArgumentException("Unknown sort column.");
        }
    }

    private List<JsonObject> liveRows(Connection c, Table table, String head, JsonObject key,
                                             Sort sort, int offset, int count) throws SQLException {
        var sql = new StringBuilder("SELECT * FROM ").append(identifier(table.name()));
        var parameters = new ArrayList<Object>();
        if (db.tracksTable(table.name())) {
            sql.append(" AS OF ?");
            parameters.add(head);
        }
        if (key != null) {
            sql.append(" WHERE ");
            sql.append(table.primaryKey().stream().map(column -> identifier(column) + " = ?").collect(Collectors.joining(" AND ")));
            for (String column : table.primaryKey()) {
                var value = key.getAsJsonPrimitive(column);
                parameters.add(value.isNumber() ? value.getAsBigDecimal() : value.getAsString());
            }
        }
        sql.append(" ORDER BY ");
        if (sort != null && !sort.byChange()) {
            String column = identifier(sort.column());
            sql.append(column).append(" IS NULL, ");
            sql.append(JSON_COLUMNS.contains(sort.column())
                    ? "CAST(" + column + " AS CHAR) COLLATE utf8mb4_bin" : column);
            sql.append(sort.descending() ? " DESC, " : " ASC, ");
        }
        sql.append(table.primaryKey().stream().map(DoltDatabase::identifier).collect(Collectors.joining(", ")));
        sql.append(" LIMIT ? OFFSET ?");
        parameters.add(count);
        parameters.add(offset);
        return DoltDatabase.rows(c, sql.toString(), r -> object(r, table.columns(), ""), parameters.toArray());
    }

    @Override public Page<TableRow> recordingRows(long id, String name, String operation, JsonObject key,
                                                  Sort sort, int offset, int limit) {
        if (EDIT_LOG.equals(name)) throw Problem.missing("The edit log is available in live rows.");
        if (operation != null && !Set.of("CHANGED", "UNCHANGED").contains(operation) && !OPERATIONS.contains(operation)) {
            throw new IllegalArgumentException("Unknown row operation.");
        }
        return db.read(c -> {
            var session = recording(c, id);
            String branchHead = headOrStop(c, session);
            var table = table(c, name, branchHead);
            validate(table, key, sort, true);
            boolean includeLive = operation == null || "UNCHANGED".equals(operation);
            var changes = db.tracksTable(name) ? changes(c, session, end(session, branchHead)) : List.<Event>of();
            var touched = new HashSet<JsonObject>();
            var items = new ArrayList<TableRow>();
            for (var event : changes) {
                if (!name.equals(event.table()) || (key != null && !key.equals(event.key()))) continue;
                touched.add(event.key());
                if (operation == null || "CHANGED".equals(operation) || event.operation().equals(operation)) {
                    items.add(new TableRow(null, event));
                }
            }
            if (includeLive && touched.isEmpty()) {
                return Page.of(liveRows(c, table, branchHead, key, sort, offset, limit + 1).stream()
                        .map(row -> new TableRow(row, null)).toList(), offset, limit);
            }
            if (includeLive) {
                // Only this prefix of unchanged rows can appear on the requested page.
                int liveCount = 0;
                for (int scanned = 0; liveCount < (long)offset + limit + 1; scanned += 256) {
                    var chunk = liveRows(c, table, branchHead, key, sort, scanned, 256);
                    for (var row : chunk) {
                        if (touched.contains(key(row, table))) continue;
                        items.add(new TableRow(row, null));
                        liveCount++;
                    }
                    if (chunk.size() < 256) break;
                }
            }
            items.sort(rowOrder(table, sort));
            return page(items, offset, limit);
        });
    }

    private static Comparator<TableRow> rowOrder(Table table, Sort sort) {
        return (a, b) -> {
            if (sort != null) {
                int order = compare(sortValue(a, sort), sortValue(b, sort), sort.descending());
                if (order != 0) return order;
            }
            for (var column : table.primaryKey()) {
                int order = compare(display(a).get(column), display(b).get(column), false);
                if (order != 0) return order;
            }
            return Long.compare(a.change() == null ? 0 : a.change().event(), b.change() == null ? 0 : b.change().event());
        };
    }

    private static JsonElement sortValue(TableRow row, Sort sort) {
        return sort.byChange() ? JSON.toJsonTree(row.change() == null ? "UNCHANGED" : row.change().operation())
                : display(row).get(sort.column());
    }

    private static JsonObject display(TableRow row) {
        if (row.change() == null) return row.row();
        return row.change().after() == null ? row.change().before() : row.change().after();
    }

    private static int compare(JsonElement a, JsonElement b, boolean descending) {
        if (a == null || a.isJsonNull()) return b == null || b.isJsonNull() ? 0 : 1;
        if (b == null || b.isJsonNull()) return -1;
        int order = a.isJsonPrimitive() && b.isJsonPrimitive() && a.getAsJsonPrimitive().isNumber() && b.getAsJsonPrimitive().isNumber()
                ? a.getAsBigDecimal().compareTo(b.getAsBigDecimal()) : text(a).compareTo(text(b));
        return descending ? -order : order;
    }

    private static String text(JsonElement value) { return value.isJsonPrimitive() ? value.getAsString() : value.toString(); }

    @Override public Page<Recording> recordings(int offset, int limit) {
        return db.read(c -> Page.of(DoltDatabase.rows(c, SESSIONS + " ORDER BY id DESC LIMIT ? OFFSET ?", r -> session(r).info(),
                limit + 1, offset), offset, limit));
    }

    @Override public Recording active() {
        return db.read(c -> {
            Session session = active(c);
            return session == null ? null : session.info();
        });
    }

    @Override public Recording start(String branch) {
        String selected = branch == null ? MAIN : branch;
        return db.write(c -> {
            if (active(c) != null) throw Problem.conflict("A recording session is already active.");
            execute(c, "INSERT INTO " + RECORDINGS + " (branch, start_head) VALUES (?, ?)", selected, branchHead(c, selected));
            return active(c).info();
        });
    }

    @Override public Recording stop(long id) {
        return db.write(c -> {
            var active = active(c);
            if (active == null || active.info().id() != id) throw Problem.conflict("This recording is no longer active.");
            return stop(c, active, branchHead(c, active.info().branch())).info();
        });
    }

    static void stopOnBranch(Connection c, String branch, String head) throws SQLException {
        var active = active(c);
        if (active != null && active.info().branch().equals(branch)) stop(c, active, head);
    }

    private static Session stop(Connection c, Session session, String head) throws SQLException {
        long id = session.info().id();
        // Keep the recorded history reachable if the inspected branch is later deleted.
        String tag = "mps-recording-" + id;
        String retained = first(c, "SELECT tag_hash FROM dolt_tags WHERE tag_name = ?", r -> r.getString(1), tag);
        if (retained == null) execute(c, "CALL DOLT_TAG(?, ?)", tag, head);
        execute(c, "UPDATE " + RECORDINGS + " SET stop_head = ?, stopped_at = CURRENT_TIMESTAMP(6) WHERE id = ?",
                retained == null ? head : retained, id);
        return recording(c, id);
    }

    @Override public Recording recording(long id) { return db.read(c -> recording(c, id).info()); }

    private static Session recording(Connection c, long id) throws SQLException {
        var session = first(c, SESSIONS + " WHERE id = ?", DoltInspector::session, id);
        if (session == null) throw Problem.missing("Recording was not found.");
        return session;
    }

    private static Session active(Connection c) throws SQLException {
        return first(c, SESSIONS + " WHERE stop_head IS NULL ORDER BY id LIMIT 1", DoltInspector::session);
    }

    private static Session session(ResultSet row) throws SQLException {
        String stop = row.getString(4);
        var stopped = row.getTimestamp(6);
        var info = new Recording(row.getLong(1), stop == null ? "ACTIVE" : "NOT ACTIVE",
                row.getTimestamp(5).toInstant().toString(), stopped == null ? null : stopped.toInstant().toString(), row.getString(2));
        return new Session(info, row.getString(3), stop);
    }

    @Override public Page<Event> events(long id, String table, String operation, int offset, int limit) {
        if (table != null && !db.tracksTable(table)) throw Problem.missing("Data table was not found.");
        if (operation != null && !OPERATIONS.contains(operation)) throw new IllegalArgumentException("Unknown row operation.");
        return db.read(c -> {
            var session = recording(c, id);
            var items = changes(c, session, end(session, headOrStop(c, session))).stream()
                    .filter(event -> (table == null || table.equals(event.table())) && (operation == null || operation.equals(event.operation())))
                    .toList();
            return page(items, offset, limit);
        });
    }

    @Override public List<Count> counts(long id) {
        return db.read(c -> {
            var session = recording(c, id);
            var counts = new LinkedHashMap<String, Map<String, Long>>();
            for (var event : changes(c, session, end(session, headOrStop(c, session)))) {
                counts.computeIfAbsent(event.table(), ignored -> new LinkedHashMap<>()).merge(event.operation(), 1L, Long::sum);
            }
            var result = new ArrayList<Count>();
            counts.forEach((table, operations) -> operations.forEach((operation, count) -> result.add(new Count(table, operation, count))));
            return result;
        });
    }

    private static String headOrStop(Connection c, Session session) throws SQLException {
        String head = first(c, "SELECT hash FROM dolt_branches WHERE name = ?", r -> r.getString(1), session.info().branch());
        return head == null ? session.stop() : head;
    }

    private static String end(Session session, String branchHead) {
        // A concurrent deletion can complete in another connection while this read is in flight.
        if (branchHead == null) throw Problem.conflict("The recorded branch changed. Refresh the recording.");
        return session.stop() == null ? branchHead : session.stop();
    }

    private List<Event> changes(Connection c, Session session, String end) throws SQLException {
        if (session.start().equals(end)) return List.of();
        Cached previous = cached;
        if (previous != null && previous.start().equals(session.start()) && previous.end().equals(end)) return previous.events();
        var history = new HashMap<String, Revision>();
        for (var revision : DoltDatabase.rows(c, "SELECT commit_hash, parents FROM DOLT_LOG(?, ?, '--parents')",
                r -> new Revision(r.getString(1), r.getString(2).split(",\\s*", 2)[0]), end, "^" + session.start())) {
            history.put(revision.hash(), revision);
        }
        var revisions = new ArrayList<Revision>();
        for (String hash = end; !hash.equals(session.start());) {
            var revision = history.get(hash);
            if (revision == null) throw Problem.conflict("The recording start is no longer on the branch’s first-parent history.");
            revisions.add(revision);
            hash = revision.parent();
        }
        Collections.reverse(revisions);
        var events = new ArrayList<Event>();
        var tables = new ArrayList<Table>();
        for (String name : db.dataTables()) tables.add(table(c, name, null));
        if (db.tracksTable(LEGACY_VALUES) && legacyValues(c, null)) tables.add(table(c, LEGACY_VALUES, null));
        for (var revision : revisions) {
            for (var table : tables) {
                if (LEGACY_VALUES.equals(table.name())
                        && !(legacyValues(c, revision.parent()) && legacyValues(c, revision.hash()))) continue;
                String order = table.primaryKey().stream()
                        .map(column -> "COALESCE(" + identifier("to_" + column) + ", " + identifier("from_" + column) + ")")
                        .collect(Collectors.joining(", "));
                try (var query = prepare(c, "SELECT * FROM DOLT_DIFF(?, ?, ?) ORDER BY " + order,
                        revision.parent(), revision.hash(), table.name()); var rs = query.executeQuery()) {
                    while (rs.next()) {
                        String operation = switch (rs.getString("diff_type")) {
                            case "added" -> "INSERT";
                            case "removed" -> "DELETE";
                            default -> "UPDATE";
                        };
                        var before = operation.equals("INSERT") ? null : object(rs, table.columns(), "from_");
                        var after = operation.equals("DELETE") ? null : object(rs, table.columns(), "to_");
                        events.add(new Event(events.size() + 1L, table.name(), operation, key(after == null ? before : after, table),
                                before, after, revision.hash()));
                    }
                }
            }
        }
        cached = new Cached(session.start(), end, List.copyOf(events));
        return events;
    }

    private static JsonObject key(JsonObject row, Table table) {
        var key = new JsonObject();
        for (String column : table.primaryKey()) key.add(column, row.get(column));
        return key;
    }

    private static JsonObject object(ResultSet rs, List<String> columns, String prefix) throws SQLException {
        var row = new JsonObject();
        var metadata = rs.getMetaData();
        for (String column : columns) {
            int i = rs.findColumn(prefix + column);
            Object value = rs.getObject(i);
            if (value == null) row.add(column, JsonNull.INSTANCE);
            else if ("JSON".equalsIgnoreCase(metadata.getColumnTypeName(i))) row.add(column, JsonParser.parseString(rs.getString(i)));
            else if (value instanceof Number || value instanceof Boolean) row.add(column, JSON.toJsonTree(value));
            else if (value instanceof java.time.LocalDateTime || value instanceof java.util.Date) {
                row.addProperty(column, rs.getTimestamp(i).toInstant().toString());
            } else row.addProperty(column, rs.getString(i));
        }
        return row;
    }

    private static <T> Page<T> page(List<T> items, int offset, int limit) {
        int start = Math.min(items.size(), offset);
        int end = (int)Math.min(items.size(), (long)start + limit + 1);
        return Page.of(items.subList(start, end), offset, limit);
    }
}
