package testbed.server;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static testbed.server.Database.prepare;
import static testbed.shared.NodeCodec.NAME;
import static testbed.shared.NodeCodec.feature;
import static testbed.shared.Wire.*;

public final class WorkspaceIsolation {
    public static void main(String[] args) throws Exception {
        var db = new Database(System.getenv("TESTBED_PG_URL"), System.getenv("TESTBED_PG_USER"),
                System.getenv().getOrDefault("TESTBED_PG_PASSWORD", ""));
        db.migrate();
        var store = new PostgresStore(db, BlockLayout.DEFAULT_TARGET_BYTES);
        require(store.repositories().isEmpty(), "Use an empty disposable PostgreSQL database.");
        try (var agreement = new AgreementRuntime(Path.of(args[0])); var workspace = new Workspace(store, agreement)) {
            var setup = workspace.setup();
            String repo = setup.repository();
            var main = setup.branch();
            var fork = workspace.createBranch(repo, "Independent branch", main.head());
            RootSummary root = store.roots(repo, main.head(), 0, 1).items().getFirst();
            State ready = checkRefresh(workspace, store, db, repo, main.id(), root);
            ready = checkEditLogFailure(workspace, db, repo, main.id(), root.id(), ready);
            ready = checkPreparedBatch(workspace, repo, main.id(), ready);
            checkIsolation(workspace, db, repo, main.id(), fork.id(), root.id(), ready);
        }
        System.out.println("Draft refresh, prepared batch atomicity, durable edit logging, rollback, branch isolation, and recording lock order passed.");
    }

    private static State checkRefresh(Workspace workspace, Store store, Database db, String repo, String branch, RootSummary root) {
        State before = workspace.state(repo, branch);
        Commit first = externalCommit(store, repo, branch, before.head(), root, "External/First");
        State fresh = workspace.state(repo, branch);
        require(first.id().equals(fresh.head()) && !before.epoch().equals(fresh.epoch()), "A clean draft did not refresh.");
        require(workspace.changes(repo, branch, before.epoch(), before.revision()).reload(), "The old feed did not request a snapshot.");
        require(workspace.state(repo.toUpperCase(Locale.ROOT), branch.toUpperCase(Locale.ROOT)).equals(fresh), "The same UUID opened another draft.");

        var command = rename(fresh, root.id(), "Pending name");
        var accepted = workspace.edit(repo, branch, command);
        Commit second = externalCommit(store, repo, branch, fresh.head(), root, "External/Second");
        require(workspace.state(repo, branch).equals(accepted.state()), "A head change dropped pending edits.");
        require(workspace.edit(repo, branch, command).equals(accepted), "An accepted retry lost its receipt.");
        expectConflict(() -> workspace.edit(repo, branch, rename(accepted.state(), root.id(), "Stale change")));
        expectConflict(() -> workspace.publish(repo, branch, publish(accepted.state())));
        State restored = workspace.discard(repo, branch, accepted.state().epoch(), accepted.state().revision());
        require(restored.head().equals(second.id()) && restored.pendingEdits() == 0, "Discard did not reload the current committed head.");
        checkRecorded(db, repo, branch, fresh.head(), command, accepted);
        return restored;
    }

    private static State checkEditLogFailure(Workspace workspace, Database db, String repo, String branch, String node, State ready) {
        Root original = workspace.root(repo, branch, node);
        var command = new Batch(UUID.randomUUID().toString(), ready.epoch(), ready.revision(),
                List.of(Edit.property(node, feature(NAME), "Logged on retry")), true);
        renameTable(db, "ALTER TABLE mpslab.working_copy_edit_log RENAME TO unavailable_edit_log");
        try {
            workspace.edit(repo, branch, command);
            throw new AssertionError("An edit succeeded while the log table was unavailable.");
        } catch (IllegalStateException failure) {
            require(failure.getCause() instanceof SQLException sql && "42P01".equals(sql.getSQLState()),
                    "The edit failed for an unexpected reason.");
        } finally {
            renameTable(db, "ALTER TABLE mpslab.unavailable_edit_log RENAME TO working_copy_edit_log");
        }
        require(workspace.state(repo, branch).equals(ready), "The failed insert advanced the draft revision.");
        require(workspace.root(repo, branch, node).equals(original), "The failed insert changed the draft tree.");
        require(workspace.changes(repo, branch, ready.epoch(), ready.revision()).batches().isEmpty(), "The failed edit entered the feed.");

        var accepted = workspace.edit(repo, branch, command);
        checkRecorded(db, repo, branch, ready.head(), command, accepted);
        return workspace.discard(repo, branch, accepted.state().epoch(), accepted.state().revision());
    }

    private static void renameTable(Database db, String sql) {
        db.write(connection -> {
            try (var rename = prepare(connection, sql)) { rename.execute(); }
            return null;
        });
    }

    private static State checkPreparedBatch(Workspace workspace, String repo, String branch, State base) {
        var roots = workspace.snapshot(repo, branch).roots();
        var first = roots.stream().filter(root -> root.tree().children().stream().anyMatch(child ->
                child.node().properties().stream().anyMatch(p -> p.feature().equals(feature(NAME))))).findFirst().orElseThrow();
        var child = first.tree().children().stream().map(Child::node).filter(node -> node.properties().stream()
                .anyMatch(p -> p.feature().equals(feature(NAME)))).findFirst().orElseThrow();
        var other = roots.stream().filter(root -> root != first).toList();

        workspace.edit(repo, branch, rename(base, other.getFirst().tree().id(), "Earlier root edit"));
        String firstId = first.tree().id(), secondId = other.get(1).tree().id(), untouched = other.get(2).tree().id();
        expectConflict(() -> workspace.edit(repo, branch, rename(base, firstId, "Legacy stale edit")));
        var accepted = workspace.edit(repo, branch, new Batch(UUID.randomUUID().toString(), base.epoch(), base.revision(),
                List.of(Edit.property(child.id(), feature(NAME), "Prepared descendant"), Edit.folder(secondId, "Prepared/Folder")), true));
        require(accepted.state().revision() == base.revision() + 2 && accepted.roots().size() == 2,
                "A prepared batch must advance one revision and identify both roots.");
        Root renamed = workspace.root(repo, branch, firstId);
        require(renamed.tree().children().stream().map(Child::node).filter(node -> node.id().equals(child.id())).findFirst().orElseThrow()
                .properties().stream().anyMatch(p -> "Prepared descendant".equals(p.value())), "The prepared patch did not reach the child.");
        require(workspace.root(repo, branch, secondId).folder().equals("Prepared/Folder"), "The prepared patch did not update the folder.");

        var beforeConflict = workspace.snapshot(repo, branch);
        expectConflict(() -> workspace.edit(repo, branch, new Batch(UUID.randomUUID().toString(), base.epoch(), base.revision(),
                List.of(Edit.folder(untouched, "Must not be applied"), Edit.folder(secondId, "Conflicting folder")), true)));
        require(workspace.snapshot(repo, branch).equals(beforeConflict), "A conflicting edit changed part of the batch.");
        return workspace.discard(repo, branch, accepted.state().epoch(), accepted.state().revision());
    }

    private static void checkRecorded(Database db, String repo, String branch, String head, Batch batch, BatchResult result) {
        db.read(connection -> {
            try (var select = prepare(connection, """
                    SELECT 1 FROM mpslab.working_copy_edit_log
                    WHERE repo_id = ? AND branch_id = ? AND base_head = ? AND epoch = ? AND batch_id = ?
                    AND base_revision = ? AND submitted_edits = ?::jsonb AND applied_edits = ?::jsonb
                    """, UUID.fromString(repo), UUID.fromString(branch), UUID.fromString(head),
                    UUID.fromString(batch.epoch()), UUID.fromString(batch.id()), batch.revision(),
                    JSON.toJson(batch.edits()), JSON.toJson(result.changes())); var row = select.executeQuery()) {
                require(row.next(), "The edit log did not retain the submitted and applied changes.");
            }
            return null;
        });
    }

    private static void checkIsolation(Workspace workspace, Database db, String repo, String branch, String fork,
                                       String node, State ready) throws Exception {
        var pending = workspace.edit(repo, branch, rename(ready, node, "Independent publish")).state();
        var forkState = workspace.state(repo, fork);
        try (var tasks = Executors.newVirtualThreadPerTaskExecutor(); var blocker = db.open()) {
            blocker.setAutoCommit(false);
            try (var hold = prepare(blocker, "SELECT id FROM mpslab.branches WHERE repo_id = ? AND id = ? FOR UPDATE",
                    UUID.fromString(repo), UUID.fromString(branch))) {
                hold.execute();
                var publishing = tasks.submit(() -> workspace.publish(repo, branch, publish(pending)));
                try {
                    waitForBlockedPublish(db);
                    require(tasks.submit(() -> workspace.state(repo, fork)).get(5, TimeUnit.SECONDS).equals(forkState),
                            "A blocked publication delayed access to another branch.");
                    checkCoordinatorHeld(db);
                } finally {
                    blocker.rollback();
                }
                require(publishing.get(10, TimeUnit.SECONDS).state().pendingEdits() == 0, "Publication did not finish.");
            }
        }
    }

    private static void waitForBlockedPublish(Database db) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        String sql = """
                SELECT EXISTS (SELECT 1 FROM pg_stat_activity
                    WHERE datname = current_database() AND wait_event_type = 'Lock'
                      AND query LIKE 'SELECT id, name, head_id FROM mpslab.branches%FOR UPDATE')
                """;
        try (var connection = db.open(); var check = prepare(connection, sql)) {
            while (System.nanoTime() < deadline) {
                try (var found = check.executeQuery()) {
                    if (found.next() && found.getBoolean(1)) return;
                }
                Thread.sleep(20);
            }
        }
        throw new AssertionError("The publisher did not wait for the branch row.");
    }

    private static void checkCoordinatorHeld(Database db) throws Exception {
        try (var connection = db.open(); var lock = prepare(connection,
                "SELECT active_id FROM mpslab.recording_control WHERE singleton FOR UPDATE NOWAIT")) {
            lock.execute();
            throw new AssertionError("The publisher waited for the branch before locking the recording coordinator.");
        } catch (SQLException blocked) {
            if (!"55P03".equals(blocked.getSQLState())) throw blocked;
        }
    }

    private static Commit externalCommit(Store store, String repo, String branch, String head, RootSummary root, String folder) {
        var tree = store.root(repo, head, root.id()).tree();
        var summary = new RootSummary(root.id(), folder, root.label(), root.concept());
        return store.publish(repo, branch, head, "External change", 1, List.of(Store.Change.put(summary, tree)));
    }

    private static Batch rename(State state, String id, String name) {
        return new Batch(UUID.randomUUID().toString(), state.epoch(), state.revision(), List.of(Edit.property(id, feature(NAME), name)));
    }

    private static Publish publish(State state) {
        return new Publish(state.epoch(), state.revision(), state.head(), "Publish pending change");
    }

    private static void expectConflict(Runnable operation) {
        try {
            operation.run();
            throw new AssertionError("A stale command changed the draft.");
        } catch (Problem problem) {
            require(problem.status == 409, "Expected a stale-head conflict.");
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
