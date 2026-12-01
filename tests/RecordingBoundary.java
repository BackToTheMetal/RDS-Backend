package testbed.server;

import com.google.gson.JsonObject;

import java.sql.Connection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static testbed.server.Database.prepare;

public final class RecordingBoundary {
    public static void main(String[] args) throws Exception {
        var database = new Database(System.getenv("TESTBED_PG_URL"), System.getenv("TESTBED_PG_USER"),
                System.getenv().getOrDefault("TESTBED_PG_PASSWORD", ""));
        database.migrate();
        var inspector = new Inspector(database);
        require(inspector.active() == null, "Use a disposable database without an active recording.");
        var key = orderedId('1');
        var untouched = orderedId('2');
        try (var other = Executors.newSingleThreadExecutor(); var writer = database.open()) {
            writer.setAutoCommit(false);
            insert(writer, key, "Before start");
            insert(writer, untouched, "Untouched " + untouched);
            var starting = other.submit(() -> { return inspector.start(); });
            checkWaiting(starting);
            update(writer, key, "Pre-existing row");
            writer.commit();
            var recording = starting.get(10, TimeUnit.SECONDS);

            update(writer, key, "Rolled back");
            writer.rollback();
            var during = orderedId('3');
            insert(writer, during, "Inserted while active");
            update(writer, key, "First update");
            update(writer, key, "Second update");
            var stopping = other.submit(() -> inspector.stop(recording.id()));
            checkWaiting(stopping);
            try (var delete = prepare(writer, "DELETE FROM mpslab.repositories WHERE id = ?", key)) { delete.executeUpdate(); }
            writer.commit();
            require(stopping.get(10, TimeUnit.SECONDS).state().equals("NOT ACTIVE"), "Stop did not finish.");
            update(writer, during, "After stop");
            writer.commit();

            var events = inspector.events(recording.id(), "repositories", null, 0, 20).items();
            require(events.stream().map(Inspector.Event::operation).toList().equals(List.of("INSERT", "UPDATE", "UPDATE", "DELETE")),
                    "Expected an insert, two separate updates, and a delete.");
            require(events.stream().map(Inspector.Event::transaction).distinct().count() == 1, "The recording split a transaction.");
            require(events.get(0).before() == null && name(events.get(0).after()).equals("Inserted while active"), "Insert values differ.");
            require(name(events.get(1).before()).equals("Pre-existing row") && name(events.get(1).after()).equals("First update"), "First update values differ.");
            require(name(events.get(2).before()).equals("First update") && name(events.get(2).after()).equals("Second update"), "Repeated update values differ.");
            require(name(events.get(3).before()).equals("Second update") && events.get(3).after() == null, "Delete lost the original values.");
            checkTableRows(inspector, recording.id(), key, untouched, during);
            try (var cleanup = prepare(writer, "DELETE FROM mpslab.repositories WHERE id IN (?, ?)", during, untouched)) {
                cleanup.executeUpdate();
            }
            writer.commit();
            try (var mutation = prepare(writer, "DELETE FROM mpslab.rec_repositories WHERE recording_id = ?", recording.id())) {
                mutation.executeUpdate();
                throw new AssertionError("Recording rows accepted a delete.");
            } catch (java.sql.SQLException expected) {
                require("55000".equals(expected.getSQLState()), "Recording row deletion returned an unexpected SQLSTATE.");
                writer.rollback();
            }
            System.out.println("Recording boundaries, inspector table visibility, sorting, filters, pagination, row lookups, and composite foreign keys passed against PostgreSQL.");
        }
    }

    private static void checkTableRows(Inspector inspector, long recording, UUID deleted, UUID untouched, UUID insertedId) {
        var fixtureKeys = List.of(deleted.toString(), untouched.toString(), insertedId.toString());
        var combined = inspector.recordingRows(recording, "repositories", null, null, null, 0, 20).items();
        var keys = combined.stream().map(RecordingBoundary::id).toList();
        require(keys.equals(keys.stream().sorted().toList()), "The combined view did not use primary-key order.");
        require(keys.stream().filter(fixtureKeys::contains).toList().equals(
                        List.of(deleted.toString(), deleted.toString(), deleted.toString(), untouched.toString(), insertedId.toString())),
                "The combined view lost or duplicated a captured or current row.");
        int split = keys.lastIndexOf(deleted.toString());
        var boundary = inspector.recordingRows(recording, "repositories", null, null, null, split, 2).items();
        require(boundary.equals(combined.subList(split, split + 2))
                        && boundary.getFirst().change().operation().equals("DELETE") && boundary.getLast().change() == null,
                "Paging or event order changed at the boundary between recorded events and current rows.");
        var changed = inspector.recordingRows(recording, "repositories", "CHANGED", null, null, 0, 20).items();
        require(changed.size() == 4 && changed.equals(combined.stream().filter(item -> item.change() != null).toList()),
                "Changed did not show every captured event and only captured events.");
        var unchanged = inspector.recordingRows(recording, "repositories", "UNCHANGED", null, null, 0, 20).items();
        require(unchanged.equals(combined.stream().filter(item -> item.change() == null).toList()),
                "Unchanged did not show exactly the untouched rows.");

        var expectedNames = List.of("First update", "Inserted while active", "Second update", "Second update", "Untouched " + untouched);
        for (boolean descending : List.of(false, true)) {
            var sort = new Inspector.Sort("name", descending);
            var sorted = inspector.recordingRows(recording, "repositories", null, null, sort, 0, 20).items();
            var names = sorted.stream().filter(item -> fixtureKeys.contains(id(item))).map(item -> name(values(item))).toList();
            require(names.equals(descending ? expectedNames.reversed() : expectedNames),
                    "Column sorting did not order current, inserted, updated, and deleted rows together.");
        }

        var existing = inspector.recordingRows(recording, "repositories", null, repositoryKey(untouched), null, 0, 2).items();
        require(existing.size() == 1 && existing.getFirst().change() == null, "The untouched row lookup did not return the current row.");
        var inserted = inspector.recordingRows(recording, "repositories", null, repositoryKey(insertedId), null, 0, 2).items();
        require(inserted.size() == 1 && name(inserted.getFirst().change().after()).equals("Inserted while active"),
                "The recording lookup did not resolve to the captured insert.");
        require(name(inspector.rows("repositories", repositoryKey(insertedId), null, 0, 2).items().getFirst()).equals("After stop"),
                "The live lookup did not return the current value.");
        var tables = inspector.tables();
        var internal = List.of("recordings", "recording_control", "schema_migrations");
        require(tables.stream().noneMatch(table -> internal.contains(table.name())), "The inspector lists an internal table.");
        for (String table : internal) {
            expectMissing(() -> inspector.rows(table, null, null, 0, 1));
            expectMissing(() -> inspector.recordingRows(recording, table, null, null, null, 0, 1));
        }
        var branches = tables.stream().filter(table -> table.name().equals("branches")).findFirst().orElseThrow();
        require(branches.primaryKey().equals(List.of("repo_id", "id")), "Composite primary key order differs.");
        require(branches.foreignKeys().stream().anyMatch(fk -> fk.targetTable().equals("commits") && fk.columns().equals(List.of(
                        new Inspector.KeyColumn("repo_id", "repo_id", 1), new Inspector.KeyColumn("head_id", "id", 2)))),
                "The branch head foreign key lost the repository part of the key.");
    }

    private static void expectMissing(Runnable lookup) {
        try {
            lookup.run();
            throw new AssertionError("The inspector returned rows from an internal table.");
        } catch (Problem missing) {
            require(missing.status == 404, "The hidden table should be reported as missing.");
        }
    }

    private static UUID orderedId(char firstDigit) {
        return UUID.fromString(firstDigit + UUID.randomUUID().toString().substring(1));
    }

    private static JsonObject values(Inspector.TableRow row) {
        if (row.change() == null) return row.row();
        return row.change().after() != null ? row.change().after() : row.change().before();
    }

    private static String id(Inspector.TableRow row) { return values(row).get("id").getAsString(); }

    private static JsonObject repositoryKey(UUID id) {
        var key = new JsonObject();
        key.addProperty("id", id.toString());
        return key;
    }

    private static String name(com.google.gson.JsonObject row) { return row.get("name").getAsString(); }
    private static void checkWaiting(Future<?> transition) throws InterruptedException {
        Thread.sleep(300);
        require(!transition.isDone(), "Recording boundary did not wait for the writing transaction.");
    }
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    private static void insert(Connection c, UUID id, String name) throws Exception {
        try (var statement = prepare(c, "INSERT INTO mpslab.repositories(id,name,model_ref) VALUES (?,?,?)", id, name, "recording-check:" + id)) {
            statement.executeUpdate();
        }
    }
    private static void update(Connection c, UUID id, String name) throws Exception {
        try (var statement = prepare(c, "UPDATE mpslab.repositories SET name = ? WHERE id = ?", name, id)) { statement.executeUpdate(); }
    }
}
