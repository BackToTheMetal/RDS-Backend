package testbed.server;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.SplittableRandom;
import java.util.UUID;

import static testbed.server.BlockFixtures.*;
import static testbed.server.Database.prepare;
import static testbed.shared.Wire.*;

public final class PostgresRootCatalogCheck {
    private record Revision(String id, List<RootSummary> roots, List<Root> snapshot) {}
    private record Fixture(Repository repo, String initial, String contentEdit, List<Branch> branches,
                           List<Revision> revisions, long recording, List<Inspector.Count> events) {}

    public static void main(String[] args) throws Exception {
        if (args.length != 4 || !args[1].matches("jdbc:postgresql://127\\.0\\.0\\.1:55433/mpsbench_catalog_check_(roots|blocks)")) {
            throw new IllegalArgumentException("Use the dedicated benchmark verification database.");
        }
        if (!List.of("roots", "blocks").contains(args[2]) || !args[1].endsWith("_" + args[2])) {
            throw new IllegalArgumentException("Choose the matching PostgreSQL layout.");
        }
        if (args[0].equals("seed")) {
            int databaseStart = args[1].lastIndexOf('/') + 1;
            try (var admin = DriverManager.getConnection(args[1].substring(0, databaseStart) + "postgres", "bench", "");
                 var statement = admin.createStatement()) {
                statement.execute("CREATE DATABASE " + args[1].substring(databaseStart));
            }
        }
        boolean blocks = args[2].equals("blocks");
        var db = new Database(args[1], "bench", "", blocks);
        db.migrate();
        var store = new PostgresStore(db, BlockLayout.DEFAULT_TARGET_BYTES);
        var inspector = new Inspector(db);
        var file = Path.of(args[3]);
        switch (args[0]) {
            case "seed" -> Files.writeString(file, JSON.toJson(seed(store, inspector, blocks)));
            case "verify" -> {
                db.migrate();
                verify(db, store, inspector, JSON.fromJson(Files.readString(file), Fixture.class), blocks);
            }
            default -> throw new IllegalArgumentException("Choose seed with the old server or verify with the new server.");
        }
    }

    private static Fixture seed(Store store, Inspector inspector, boolean blocks) {
        require(store.repositories().isEmpty(), "Seed requires a fresh database.");
        var repo = new Repository(UUID.randomUUID().toString(), "Catalog migration check", "test:catalog");
        var a = node("a", 0, List.of());
        var b = node("b", 0, List.of());
        var c = node("c", 0, List.of());
        var bytes = new byte[9000];
        new SplittableRandom(32).nextBytes(bytes);
        String longLabel = Base64.getEncoder().encodeToString(bytes);

        var main = store.initialize(repo, List.of(change(b, "work", "same"), change(a, "work", "same"), change(c, "work", longLabel)));
        var recording = inspector.start();
        var content = store.publish(repo.id(), main.id(), main.head(), "Change payload", 1, List.of(change(resizeText(a, 2048), "work", "same")));
        var renamed = store.publish(repo.id(), main.id(), content.id(), "Rename and move", 1, List.of(change(b, "aaa", "moved")));
        var topic = store.createBranch(repo.id(), "historical-topic", main.head());
        var removed = store.publish(repo.id(), topic.id(), topic.head(), "Remove a root", 1, List.of(Store.Change.remove(c.id())));
        var revisions = new ArrayList<>(List.of(main.head(), content.id(), renamed.id(), removed.id()));
        if (blocks) {
            revisions.add(store.merge(repo.id(), main.id(), renamed.id(), topic.id(), removed.id(), "Merge a root deletion").id());
        }
        var snapshots = revisions.stream()
                .map(id -> new Revision(id, store.roots(repo.id(), id, 0, 20).items(), store.snapshot(repo.id(), id)))
                .toList();
        return new Fixture(repo, main.head(), content.id(), store.branches(repo.id()), snapshots, recording.id(), inspector.counts(recording.id()));
    }

    private static void verify(Database db, Store store, Inspector inspector, Fixture fixture, boolean blocks) {
        String repo = fixture.repo().id();
        require(store.branches(repo).equals(fixture.branches()), "Migration changed branch heads.");
        require(inspector.counts(fixture.recording()).equals(fixture.events()), "Backfill altered the active recording.");
        for (var revision : fixture.revisions()) {
            require(revision.snapshot().equals(store.snapshot(repo, revision.id())), "Migration changed a historical tree.");
            for (int offset = 0; offset < revision.roots().size(); offset++) {
                var page = store.roots(repo, revision.id(), offset, 1);
                require(page.items().equals(List.of(revision.roots().get(offset))) && page.more() == (offset + 1 < revision.roots().size()),
                        "Root order or pagination changed.");
            }
            var end = store.roots(repo, revision.id(), 100, 5);
            require(end.items().isEmpty() && !end.more(), "Page beyond the end should be empty.");
        }
        require(catalog(db, repo, fixture.initial()).equals(catalog(db, repo, fixture.contentEdit())), "Content-only history copied the catalog.");

        int catalogs = inspector.rows("root_catalogs", null, null, 0, 50).items().size();
        var historical = store.createBranch(repo, "catalog-test", fixture.contentEdit());
        require(inspector.rows("root_catalogs", null, null, 0, 50).items().size() == catalogs, "A fork copied the catalog.");
        var removal = store.publish(repo, historical.id(), historical.head(), "Delete every root", 3,
                List.of(Store.Change.remove("a"), Store.Change.remove("b"), Store.Change.remove("c")));
        require(store.roots(repo, removal.id(), 0, 10).items().isEmpty(), "Deleted roots remained in the catalog.");
        var added = node("c", 0, List.of());
        var restored = store.publish(repo, historical.id(), removal.id(), "Reuse root ID", 1, List.of(change(added, "archive", "restored")));
        require(store.roots(repo, restored.id(), 0, 10).items().equals(List.of(new RootSummary("c", "archive", "restored", added.concept().name()))),
                "Reusing a root ID returned stale metadata.");
        var altered = store.publish(repo, historical.id(), restored.id(), "Content only", 1, List.of(change(resizeText(added, 4096), "archive", "restored")));
        require(catalog(db, repo, restored.id()).equals(catalog(db, repo, altered.id())), "An unchanged catalog was duplicated.");
        if (blocks) {
            var fork = store.createBranch(repo, "catalog-merge", restored.id());
            var independent = node("d", 0, List.of());
            var source = store.publish(repo, fork.id(), fork.head(), "Add an independent root", 1, List.of(change(independent, "archive", "added")));
            var merged = store.merge(repo, historical.id(), altered.id(), fork.id(), source.id(), "Merge new root");
            require(store.roots(repo, merged.id(), 0, 10).items().stream().map(RootSummary::id).toList().equals(List.of("d", "c")),
                    "A merge did not publish its root catalog.");
        }
        int pageMissing = 0;
        try { store.roots(repo, UUID.randomUUID().toString(), 0, 10); }
        catch (Problem problem) { pageMissing = problem.status; }
        require(pageMissing == 404, "An unknown revision should be missing.");
        require(inspector.counts(fixture.recording()).stream().anyMatch(item -> item.table().equals("root_catalog_entries")),
                "The inspector omitted recorded catalog edits.");
        require(store.clear() == 1 && inspector.rows("root_catalogs", null, null, 0, 5).items().isEmpty()
                && inspector.recordings(0, 5).items().isEmpty(), "Clear did not remove catalog rows and recordings.");
        System.out.println((blocks ? "PostgreSQL Blocks" : "PostgreSQL") + " catalog migration, ordering, version reuse, and clear checks passed.");
    }

    private static Store.Change change(Node tree, String folder, String label) {
        return Store.Change.put(new RootSummary(tree.id(), folder, label, tree.concept().name()), tree);
    }

    private static UUID catalog(Database db, String repo, String revision) {
        return db.read(c -> {
            try (var q = prepare(c, "SELECT catalog_id FROM mpslab.commit_root_catalogs WHERE repo_id = ? AND commit_id = ?",
                    UUID.fromString(repo), UUID.fromString(revision)); var rows = q.executeQuery()) {
                require(rows.next(), "The revision is missing a catalog.");
                return rows.getObject(1, UUID.class);
            }
        });
    }
}
