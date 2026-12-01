package testbed.server;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.Map;

import static testbed.shared.Wire.Experiments;

final class InspectorRoutes {
    private record StartRecording(String branch) {}

    private InspectorRoutes() {}

    static Routes create(Inspection inspector, Experiments experiments) {
        var routes = new Routes();
        routes.get("/health", r -> Map.of("status", "ready"));
        routes.get("/experiments", r -> experiments);
        routes.get("/branches", r -> inspector.branches());
        routes.get("/tables", r -> inspector.tables());
        routes.get("/tables/:table/rows", r -> inspector.rows(r.query("branch"), r.path("table"),
                rowKey(r), rowSort(r), r.offset(), r.limit()));
        routes.get("/recordings", r -> inspector.recordings(r.offset(), r.limit()));
        routes.get("/recordings/active", r -> inspector.active());
        routes.post("/recordings/start", r -> inspector.start(r.body(StartRecording.class).branch()));
        String recording = "/recordings/:id";
        routes.get(recording, r -> inspector.recording(id(r)));
        routes.get(recording + "/counts", r -> inspector.counts(id(r)));
        routes.get(recording + "/events", r -> inspector.events(id(r), r.query("table"), r.query("operation"), r.offset(), r.limit()));
        routes.get(recording + "/rows", r -> inspector.recordingRows(id(r), r.query("table"), r.query("operation"),
                rowKey(r), rowSort(r), r.offset(), r.limit()));
        routes.post(recording + "/stop", r -> { r.body(JsonObject.class); return inspector.stop(id(r)); });
        return routes;
    }

    private static long id(Routes.Call request) { return Long.parseLong(request.path("id")); }

    private static JsonObject rowKey(Routes.Call request) {
        String value = request.query("key");
        if (value == null) return null;
        var key = JsonParser.parseString(value);
        if (!key.isJsonObject()) throw new IllegalArgumentException("A row key must be a JSON object.");
        return key.getAsJsonObject();
    }

    private static Inspection.Sort rowSort(Routes.Call request) {
        String column = request.query("sort");
        if (column == null) return null;
        return switch (request.query("direction", "asc")) {
            case "asc" -> new Inspection.Sort(column, false);
            case "desc" -> new Inspection.Sort(column, true);
            default -> throw new IllegalArgumentException("Unknown sort direction.");
        };
    }
}
