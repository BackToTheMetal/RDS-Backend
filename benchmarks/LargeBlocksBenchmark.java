package testbed.server;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import static testbed.server.BlockFixtures.require;
import static testbed.server.PersistenceBenchmark.timed;
import static testbed.shared.Wire.*;

final class LargeBlocksBenchmark {
    private static final int IMPORT_BATCH = 16;
    private static final int LEAVES = 224;
    private static final int BLOBS = 32;
    private static final int BLOB_BYTES = 16 * 1024;
    private static final int PAGE_SIZE = 25;
    private static final int PAGE_SAMPLES = 24;
    private static final Feature CONCEPT = new Feature("scale.ModelNode", "ModelNode");
    private static final Feature NAME = new Feature("scale.name", "name");
    private static final Feature TEXT = new Feature("scale.text", "text");
    private static final Feature CHILD = new Feature("scale.children", "children");
    private static final Feature LINK = new Feature("scale.ref", "ref");
    private static final Comparator<RootSummary> ROOT_ORDER = Comparator.comparing(RootSummary::folder)
            .thenComparing(RootSummary::label).thenComparing(RootSummary::id);

    private enum Edit {
        LEAF("leaf-property"), BLOB("inline-value"), INSERT("early-sibling"), FOLDER("root-folder");
        final String operation;
        Edit(String operation) { this.operation = operation; }
    }

    private record Recipe(int leaf, int blob, boolean inserted, int folder) {
        Recipe edit(Edit kind, int stamp) {
            return switch (kind) {
                case LEAF -> new Recipe(stamp, blob, inserted, folder);
                case BLOB -> new Recipe(leaf, stamp, inserted, folder);
                case INSERT -> new Recipe(leaf, blob, !inserted, folder);
                case FOLDER -> new Recipe(leaf, blob, inserted, stamp);
            };
        }
    }

    private record Version(Recipe recipe, RootSummary summary, String digest) {}
    private record Fixture(Store.Change change, Version version, long bytes, int nodes) {}
    private record Revision(String id, int depth, List<Version> roots) {
        Revision { roots = List.copyOf(roots); }
    }
    private record Seed(Branch branch, Revision revision) {}

    private final PersistenceBenchmark bench;
    private final Store store;
    private final String repo;
    private final EnumMap<Edit, Integer> payloadSamples = new EnumMap<>(Edit.class);

    LargeBlocksBenchmark(PersistenceBenchmark benchmark) {
        bench = benchmark;
        store = benchmark.store;
        repo = benchmark.repo.id();
    }

    void run(int commits, int dataMiB, int topics, int editsPerTopic) throws Exception {
        require(commits >= 40 && dataMiB >= 16 && topics >= 2 && editsPerTopic >= 1, "Use a corpus and history large enough for the checkpoints.");
        bench.emit("meta", "mode", "gigabyte", "depthGoal", commits, "targetMiB", dataMiB,
                "topics", topics, "editsPerTopic", editsPerTopic, "heapBytes", Runtime.getRuntime().maxMemory(),
                "targetBytes", BlockLayout.DEFAULT_TARGET_BYTES, "engine", bench.engineVersion(),
                "java", System.getProperty("java.version"), "startTime", Instant.now().toString());
        bench.storage("empty", 0, 0);
        var seeded = seed((long) dataMiB * 1024 * 1024);
        var seedRevision = seeded.revision();
        var current = new ArrayList<>(seedRevision.roots());
        var head = seedRevision;
        var old = seedRevision;
        pages("history", head, 1);
        snapshot("seed", head, 1, 1);

        String previous = head.id();
        for (int depth = 1; depth <= commits; depth++) {
            previous = publish("growth", seeded.branch().id(), previous, current, depth, depth, 1, depth > commits / 2);
            if (depth == commits / 4) old = new Revision(previous, depth, current);
            if (List.of(100, commits / 4, commits / 2, commits).contains(depth)) {
                head = new Revision(previous, depth, current);
                pages("history", head, 1);
                bench.storage("main", depth, 1);
            }
            if (depth % 100 == 0 || depth == commits) {
                checkDisk();
                bench.progress("main depth " + depth + "/" + commits);
            }
        }
        var olderTopic = old;
        var tipTopic = head;
        for (int topic = 1; topic <= topics; topic++) {
            var from = topic % 2 == 0 ? head : old;
            String name = "topic-%02d".formatted(topic);
            var fork = timed(() -> store.createBranch(repo, name, from.id()));
            require(fork.value().head().equals(from.id()), "A branch forked from the wrong revision.");
            bench.sample("fork", topic % 2 == 0 ? "from-tip" : "from-history", from.depth(), topic + 1, fork.nanos());
            String tip = fork.value().head();
            var topicRoots = new ArrayList<>(from.roots());
            for (int edit = 1; edit <= editsPerTopic; edit++) {
                tip = publish("branch-publish", fork.value().id(), tip, topicRoots, 100000 + topic * 1000 + edit,
                        from.depth(), topic + 1, false);
            }
            if (topic % 2 == 0) tipTopic = new Revision(tip, from.depth() + editsPerTopic, topicRoots);
            else olderTopic = new Revision(tip, from.depth() + editsPerTopic, topicRoots);
            if (List.of(8, 24, topics).contains(topic)) {
                require(store.branches(repo).size() == topic + 1, "Unexpected branch count.");
                pages("branches", head, topic + 1);
                bench.storage("branches", commits, topic + 1);
                checkDisk();
                bench.progress("verified " + topic + "/" + topics + " edited branches");
            }
        }

        historicalPages(old, topics + 1);
        concurrentPages(head, topics + 1);
        snapshot("main", head, topics + 1, 2);
        snapshot("historical", old, topics + 1, 1);
        snapshot("topic-from-history", olderTopic, topics + 1, 1);
        snapshot("topic-from-tip", tipTopic, topics + 1, 1);
        merge(head, topics + 1, false);
        merge(head, topics + 3, true);
        bench.storage("after-merges", commits, topics + 5);
        bench.emit("complete", "mode", "gigabyte", "depth", commits, "topics", topics, "endTime", Instant.now().toString());
        bench.progress("gigabyte workload complete");
    }

    private Seed seed(long targetBytes) throws Exception {
        var main = store.initialize(bench.repo, List.of());
        String head = main.head();
        long bytes = 0;
        long nodes = 0;
        long inlineBytes = 0;
        int imports = 0;
        var roots = new ArrayList<Version>();
        while (bytes < targetBytes) {
            var changes = new ArrayList<Store.Change>();
            while (changes.size() < IMPORT_BATCH && bytes < targetBytes) {
                int index = roots.size();
                var next = fixture(index, new Recipe(0, 0, false, 0));
                roots.add(next.version());
                changes.add(next.change());
                bytes += next.bytes();
                nodes += next.nodes();
                if (hasBlobs(index)) inlineBytes += (long) BLOBS * BLOB_BYTES;
            }
            imports++;
            var write = bench.timedPublish(main.id(), head, "Import batch " + imports, changes);
            head = write.value().id();
            bench.sample("seed", "import-batch", imports, 1, write.nanos());
            if (imports % 8 == 0 || bytes >= targetBytes) {
                checkDisk();
                bench.progress("imported " + bytes / (1024 * 1024) + " MiB in " + roots.size() + " roots");
            }
        }
        String fingerprint = PostgresStore.digest(String.join("", roots.stream().map(Version::digest).toList()));
        bench.emit("corpus", "logicalBytes", bytes, "nodes", nodes, "roots", roots.size(),
                "inlineValueBytes", inlineBytes, "importBatches", imports, "fingerprint", fingerprint);
        bench.storage("seeded", 0, 1);
        bench.progress("seed complete");
        return new Seed(main, new Revision(head, 0, roots));
    }

    private String publish(String stage, String branch, String head, List<Version> roots, int stamp,
                           int depth, int refs, boolean capturePayload) {
        Edit kind = stamp % 100 == 0 ? Edit.FOLDER : stamp % 13 == 0 ? Edit.INSERT : stamp % 7 == 0 ? Edit.BLOB : Edit.LEAF;
        int index = Math.floorMod(stamp * 97, roots.size());
        if (kind == Edit.BLOB && !hasBlobs(index)) index = index == 0 ? 1 : index - 1;
        var changed = fixture(index, roots.get(index).recipe().edit(kind, stamp));
        var published = bench.timedPublish(branch, head, kind.operation, List.of(changed.change()));
        roots.set(index, changed.version());
        String revision = published.value().id();
        bench.sample(stage, kind.operation, depth, refs, published.nanos());
        if (capturePayload && payloadSamples.getOrDefault(kind, 0) < 5) {
            var payload = bench.payload(head, revision);
            bench.emit("payload", "operation", kind.operation, "depth", depth, "rows", payload.rows(), "bytes", payload.bytes());
            payloadSamples.merge(kind, 1, Integer::sum);
        }
        return revision;
    }

    private void pages(String scenario, Revision revision, int refs) {
        var order = summaries(revision);
        int tail = Math.max(0, order.size() - PAGE_SIZE);
        for (int index = -3; index < PAGE_SAMPLES; index++) {
            long first = rootPage(revision, order, 0);
            long last = rootPage(revision, order, tail);
            var history = timed(() -> store.history(repo, revision.id(), 0, PAGE_SIZE));
            require(history.value().items().getFirst().id().equals(revision.id()), "History did not start at the selected revision.");
            if (index >= 0) {
                bench.sample(scenario, "roots-first", revision.depth(), refs, first);
                bench.sample(scenario, "roots-last", revision.depth(), refs, last);
                bench.sample(scenario, "history-first", revision.depth(), refs, history.nanos());
            }
        }
    }

    private void historicalPages(Revision revision, int refs) {
        var order = summaries(revision);
        for (int index = 0; index < PAGE_SAMPLES; index++) {
            bench.sample("history-read", "roots-first", revision.depth(), refs, rootPage(revision, order, 0));
        }
    }

    private void concurrentPages(Revision revision, int refs) throws Exception {
        var order = summaries(revision);
        int clients = 4;
        int requests = 20;
        var ready = new CountDownLatch(clients);
        var gate = new CountDownLatch(1);
        Callable<List<Long>> client = () -> {
            ready.countDown();
            gate.await();
            var samples = new ArrayList<Long>();
            for (int index = 0; index < requests; index++) samples.add(rootPage(revision, order, 0));
            return samples;
        };
        try (var workers = Executors.newFixedThreadPool(clients)) {
            var jobs = new ArrayList<java.util.concurrent.Future<List<Long>>>();
            for (int index = 0; index < clients; index++) jobs.add(workers.submit(client));
            ready.await();
            long started = System.nanoTime();
            gate.countDown();
            var samples = new ArrayList<Long>();
            for (var job : jobs) samples.addAll(job.get());
            long duration = System.nanoTime() - started;
            for (long elapsed : samples) bench.sample("concurrent", "roots-first", revision.depth(), refs, elapsed);
            bench.emit("throughput", "scenario", "concurrent", "operation", "roots-first", "clients", clients,
                    "requests", samples.size(), "nanos", duration);
        }
    }

    private long rootPage(Revision revision, List<RootSummary> order, int offset) {
        var result = timed(() -> store.roots(repo, revision.id(), offset, PAGE_SIZE));
        int end = Math.min(offset + PAGE_SIZE, order.size());
        require(result.value().items().equals(order.subList(offset, end)) && result.value().more() == (end < order.size()),
                "The root page differs from the expected revision.");
        return result.nanos();
    }

    private static List<RootSummary> summaries(Revision revision) {
        return revision.roots().stream().map(Version::summary).sorted(ROOT_ORDER).toList();
    }

    private void snapshot(String operation, Revision revision, int refs, int repeats) {
        for (int index = 0; index < repeats; index++) {
            bench.progress("reading full " + operation + " snapshot " + (index + 1) + "/" + repeats);
            long started = System.nanoTime();
            try {
                var loaded = timed(() -> store.snapshot(repo, revision.id()));
                verifySnapshot(loaded.value(), revision);
                bench.sample("snapshot", operation, revision.depth(), refs, loaded.nanos());
            } catch (OutOfMemoryError heap) {
                bench.emit("resource-limit", "scenario", "snapshot", "operation", operation, "depth", revision.depth(),
                        "branches", refs, "nanos", System.nanoTime() - started, "reason", "Java heap exhausted");
                bench.progress("heap limit reached while reading full " + operation + " snapshot");
                return;
            }
        }
    }

    private static void verifySnapshot(List<Root> loaded, Revision revision) {
        require(loaded.size() == revision.roots().size(), "The snapshot has the wrong root count.");
        var byId = new HashMap<String, Version>();
        for (var version : revision.roots()) byId.put(version.summary().id(), version);
        for (var root : loaded) {
            var version = byId.remove(root.tree().id());
            require(version != null && version.summary().folder().equals(root.folder())
                            && version.digest().equals(PostgresStore.digest(JSON.toJson(root.tree()))),
                    "Snapshot reconstruction differs for " + root.tree().id() + ".");
        }
    }

    private void merge(Revision base, int refs, boolean conflict) {
        String operation = conflict ? "competing-block" : "independent-blocks";
        var left = store.createBranch(repo, operation + "-left", base.id());
        var right = store.createBranch(repo, operation + "-right", base.id());
        int rootIndex = 1;
        int stamp = conflict ? 3100001 : 3200001;
        var original = base.roots().get(rootIndex).recipe();
        var a = fixture(rootIndex, original.edit(Edit.LEAF, stamp));
        var b = fixture(rootIndex, original.edit(conflict ? Edit.LEAF : Edit.BLOB, stamp + 1));
        var leftHead = bench.timedPublish(left.id(), left.head(), "Left merge edit", List.of(a.change())).value();
        var rightHead = bench.timedPublish(right.id(), right.head(), "Right merge edit", List.of(b.change())).value();
        bench.progress("testing merge for " + operation);
        long started = System.nanoTime();
        try {
            var merged = timed(() -> store.merge(repo, left.id(), leftHead.id(), right.id(), rightHead.id(), operation));
            require(!conflict, "A competing edit merged unexpectedly.");
            require(merged.value().parents().equals(List.of(leftHead.id(), rightHead.id())), "The merge lost a parent.");
            bench.sample("merge", operation, base.depth(), refs + 2, merged.nanos());
            var expected = new ArrayList<>(base.roots());
            expected.set(rootIndex, fixture(rootIndex, original.edit(Edit.LEAF, stamp).edit(Edit.BLOB, stamp + 1)).version());
            snapshot("merged", new Revision(merged.value().id(), base.depth() + 2, expected), refs + 2, 1);
        } catch (Problem problem) {
            require(conflict && problem.status == 409, "Unexpected merge error.");
            long elapsed = System.nanoTime() - started;
            require(store.branch(repo, left.id()).head().equals(leftHead.id()), "The conflict changed the target head.");
            bench.sample("merge", operation, base.depth(), refs + 2, elapsed);
        } catch (OutOfMemoryError heap) {
            require(store.branch(repo, left.id()).head().equals(leftHead.id()), "The heap-limited merge advanced the target.");
            bench.emit("resource-limit", "scenario", "merge", "operation", operation, "depth", base.depth(),
                    "branches", refs + 2, "nanos", System.nanoTime() - started, "reason", "Java heap exhausted");
            bench.progress("heap limit reached during " + operation + " merge");
        }
    }

    private static Fixture fixture(int index, Recipe recipe) {
        String id = "root-%05d".formatted(index);
        boolean nested = index % 3 != 0;
        boolean blobs = hasBlobs(index);
        var children = new ArrayList<Child>();
        if (recipe.inserted()) children.add(new Child(CHILD, node(id + "-inserted", "inserted", "", List.of(), List.of())));
        for (int group = 0; group < 8; group++) {
            var items = nested ? new ArrayList<Child>() : children;
            for (int position = 0; position < LEAVES / 8; position++) {
                int leaf = group * (LEAVES / 8) + position;
                String name = leaf == 0 && recipe.leaf() != 0 ? "edit-" + recipe.leaf() : "leaf-" + leaf;
                var links = leaf % 23 == 0 ? List.of(new Association(LINK, new Target(null, id, null))) : List.<Association>of();
                items.add(new Child(CHILD, node(id + "-n" + leaf, name, value(index, leaf, 0, 160 + (leaf % 4) * 92), links, List.of())));
            }
            if (blobs) {
                for (int position = 0; position < BLOBS / 8; position++) {
                    int blob = group * (BLOBS / 8) + position;
                    int stamp = blob == 0 ? recipe.blob() : 0;
                    items.add(new Child(CHILD, node(id + "-b" + blob, "inline-" + blob,
                            value(index, 1000 + blob, stamp, BLOB_BYTES), List.of(), List.of())));
                }
            }
            if (nested) children.add(new Child(CHILD, node(id + "-g" + group, "section-" + group, "", List.of(), items)));
        }
        var root = node(id, id, "", List.of(new Association(LINK, new Target(null, id + "-n" + (LEAVES - 1), null))), children);
        String folder = recipe.folder() == 0 ? "section-%02d".formatted(index % 16) : "moved-%08d".formatted(recipe.folder());
        var summary = new RootSummary(id, folder, id, CONCEPT.name());
        String json = JSON.toJson(root);
        var version = new Version(recipe, summary, PostgresStore.digest(json));
        int nodes = 1 + LEAVES + (blobs ? BLOBS : 0) + (nested ? 8 : 0) + (recipe.inserted() ? 1 : 0);
        return new Fixture(Store.Change.put(summary, root), version, BlockLayout.bytes(json), nodes);
    }

    private static Node node(String id, String name, String text, List<Association> links, List<Child> children) {
        return new Node(id, CONCEPT, List.of(new Property(NAME, name), new Property(TEXT, text)), links, children);
    }

    private static boolean hasBlobs(int index) { return index % 8 != 0; }

    private static String value(int root, int node, int stamp, int encodedBytes) {
        long seed = ((long) root << 40) ^ ((long) node << 28) ^ stamp;
        byte[] bytes = new byte[encodedBytes * 3 / 4];
        new SplittableRandom(seed).nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    private static void checkDisk() throws Exception {
        var volume = Files.getFileStore(Path.of(System.getenv("BENCH_DOLT_DATA")));
        require(volume.getUsableSpace() >= 2L * 1024 * 1024 * 1024, "The benchmark volume has less than 2 GiB free.");
    }
}
