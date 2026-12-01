package testbed.server;

import com.google.gson.JsonObject;

import java.util.List;

import static testbed.shared.Wire.Page;

interface Inspection {
    record Recording(long id, String state, String started, String stopped, String branch) {
        Recording(long id, String state, String started, String stopped) { this(id, state, started, stopped, null); }
    }
    record KeyColumn(String column, String targetColumn, int position) {}
    record ForeignKey(String targetTable, List<KeyColumn> columns) {}
    record Table(String name, boolean changes, List<String> columns, List<String> primaryKey, List<ForeignKey> foreignKeys,
                 boolean liveOnly) {}
    record Event(long event, String table, String operation, JsonObject key, JsonObject before, JsonObject after, String transaction) {}
    record TableRow(JsonObject row, Event change) {}
    record Count(String table, String operation, long rows) {}
    record Sort(String column, boolean descending) {
        boolean byChange() { return "@change".equals(column); }
    }

    List<Table> tables();
    Page<JsonObject> rows(String branch, String table, JsonObject key, Sort sort, int offset, int limit);
    Page<TableRow> recordingRows(long id, String table, String operation, JsonObject key, Sort sort, int offset, int limit);
    Page<Recording> recordings(int offset, int limit);
    Recording active();
    Recording start(String branch);
    Recording stop(long id);
    Recording recording(long id);
    Page<Event> events(long id, String table, String operation, int offset, int limit);
    List<Count> counts(long id);
    default List<String> branches() { return List.of(); }
}
