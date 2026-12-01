package testbed.server;

import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

import static testbed.server.BlockFixtures.*;
import static testbed.server.Database.prepare;
import static testbed.shared.Wire.*;

public final class PersistenceBenchmark {
    private static final int TARGET = BlockLayout.DEFAULT_TARGET_BYTES;
    private static final int SMALL = 54, MEDIUM = 12;
    private static final int WIDE = SMALL + MEDIUM, STRUCTURAL = WIDE + 1, NESTED = WIDE + 3, DEEP = NESTED + 1, LARGE = DEEP + 1;
    private static final int FANOUT = 32, COMMITS_PER_BRANCH = 12;
    private static final List<String> SHAPES = List.of("small-property", "wide-property", "deep-property",
            "oversized-property", "early-insertion", "subtree-move", "batch-12");

    record Timed<T>(T value, long nanos) {}
    private record ReadOp(String name, Supplier<?> action) {}
    record Payload(int rows, long bytes) {}
    private final String profile;
    private final boolean blocks;
    private final boolean dolt;
    private final String name;
    private final Database pg;
    private final DoltDatabase nativeDb;
    final Store store;
    private final PrintWriter out;
    final Repository repo;
    private final List<Node> initial;
    private List<Node> middle;
    private String main;
    private final List<String> revisions = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        if (args.length < 5 || args.length != (args[2].equals("gigabyte") ? 8 : 5)
                || !List.of("postgres", "postgres-blocks", "dolt", "dolt-blocks").contains(args[0])
                || !args[1].matches("mpsbench_[a-z0-9_]{1,39}")
                || !List.of("history", "scale", "recheck", "provision", "catalog", "gigabyte").contains(args[2])) {
            throw new IllegalArgumentException("Usage: profile mpsbench_database mode results.jsonl commits [sizeMiB topics editsPerTopic]");
        }
        if (args[2].equals("gigabyte") && !args[0].endsWith("-blocks")) throw new IllegalArgumentException("Use a block profile.");
        Path output = Path.of(args[3]);
        try (var writer = new PrintWriter(Files.newBufferedWriter(output))) {
            var bench = new PersistenceBenchmark(args[0], args[1], args[2], writer);
            int commits = Integer.parseInt(args[4]);
            switch (args[2]) {
                case "recheck" -> bench.recheck(commits);
                case "catalog" -> bench.catalogWrites(commits);
                case "gigabyte" -> new LargeBlocksBenchmark(bench).run(commits,
                        Integer.parseInt(args[5]), Integer.parseInt(args[6]), Integer.parseInt(args[7]));
                case "provision" -> { }
                default -> bench.run(args[2], commits);
            }
        }
    }

    private PersistenceBenchmark(String profile, String name, String mode, PrintWriter out) throws SQLException {
        this.profile = profile;
        this.name = name;
        this.out = out;
        this.blocks = profile.endsWith("-blocks");
        this.dolt = profile.startsWith("dolt");
        int pgPort = Integer.parseInt(System.getenv().getOrDefault("BENCH_POSTGRES_PORT", "55433"));
        int doltPort = Integer.parseInt(System.getenv().getOrDefault("BENCH_DOLT_PORT", "33317"));
        if (pgPort == 54832 || doltPort == 3307) throw new IllegalArgumentException("Use the isolated database engines.");
        if (dolt) {
            pg = null;
            nativeDb = new DoltDatabase("jdbc:mysql://127.0.0.1:" + doltPort + "/?sslMode=DISABLED&connectTimeout=5000&connectionTimeZone=UTC",
                    "root", "", name, blocks);
            nativeDb.migrate();
            store = new DoltStore(nativeDb, blocks ? new DoltBlockStore(TARGET) : null);
        } else {
            var base = "jdbc:postgresql://127.0.0.1:" + pgPort + "/";
            if (!mode.equals("recheck")) {
                try (var c = DriverManager.getConnection(base + "postgres", "bench", ""); var stmt = c.createStatement()) {
                    stmt.execute("CREATE DATABASE " + name);
                }
            }
            pg = new Database(base + name, "bench", "", blocks);
            pg.migrate();
            nativeDb = null;
            store = new PostgresStore(pg, TARGET);
        }
        var repositories = store.repositories();
        if (mode.equals("recheck")) {
            require(repositories.size() == 1 && repositories.getFirst().name().equals("Persistence benchmark"), "Use the completed history benchmark database.");
            repo = repositories.getFirst();
        } else {
            require(repositories.isEmpty(), "Use an empty benchmark database.");
            repo = new Repository(UUID.randomUUID().toString(), "Persistence benchmark", "bench:model");
        }
        initial = switch (mode) {
            case "scale", "catalog" -> scaleCorpus();
            case "gigabyte" -> List.of();
            default -> historyCorpus();
        };
    }

    private void catalogWrites(int samples) throws Exception {
        var branch = store.initialize(repo, initial.stream().map(BlockFixtures::put).toList());
        var root = initial.getFirst();
        String head = branch.head();
        emit("meta", "mode", "catalog", "roots", initial.size(), "targetBytes", TARGET, "depthGoal", samples, "engine", engineVersion());
        storage("seeded", 0, 1);
        for (int index = -4; index < samples; index++) {
            String folder = index % 2 == 0 ? "changed-folder-a" : "changed-folder-b";
            var summary = new RootSummary(root.id(), folder, root.id(), root.concept().name());
            var published = timedPublish(branch.id(), head, "Move root to another folder", List.of(Store.Change.put(summary, root)));
            head = published.value().id();
            require(store.roots(repo.id(), head, 0, 1).items().equals(List.of(summary)), "The moved root was not visible.");
            if (index >= 0) sample("catalog", "move-root", index + 1, 1, published.nanos());
        }
        storage("catalog-moves", samples + 4, 1);
        emit("complete", "mode", "catalog", "depth", samples);
        progress("measured root moves with " + initial.size() + " root summaries");
    }

    private void recheck(int depth) {
        var branches = store.branches(repo.id());
        var current = branches.stream().filter(b -> b.name().equals("main")).findFirst().orElseThrow();
        var expected = new ArrayList<>(initial);
        for (int i = 1; i <= depth; i++) edit(expected, historyEdit(i), i);
        verify(current.head(), expected);
        var historical = store.history(repo.id(), current.head(), depth - depth / 4, 1).items().getFirst();
        emit("meta", "mode", "recheck", "roots", initial.size(), "targetBytes", TARGET, "depthGoal", depth, "engine", engineVersion());
        reads("repeat", current.head(), historical.id(), depth, branches.size(), 32);
        recordings(current.head(), expected, depth, branches.size() + 2);
        emit("complete", "mode", "recheck", "depth", depth);
        progress("finished mature reads and recording checks");
    }

    private void recordings(String head, List<Node> expected, int depth, int branches) {
        var control = store.createBranch(repo.id(), "recording-control", head);
        var recorded = store.createBranch(repo.id(), "recording-test", head);
        Inspection inspector = dolt ? new DoltInspector(nativeDb) : new Inspector(pg);
        int requests = 24;
        for (var branch : List.of(control, recorded)) {
            boolean recording = branch.id().equals(recorded.id());
            var session = recording ? inspector.start(branch.name()) : null;
            var contents = new ArrayList<>(expected);
            String revision = head;
            for (int i = 0; i < requests; i++) {
                String kind = i % 4 == 0 ? "wide-property" : "small-property";
                int slot = 600_000 + i;
                var published = timedPublish(branch.id(), revision, kind, edit(contents, kind, slot, recording ? slot + 100_000 : slot));
                revision = published.value().id();
                sample("recording", recording ? "publish-recorded" : "publish-control", depth + i, branches, published.nanos());
            }
            if (recording) {
                long id = session.id();
                inspector.stop(id);
                var counts = timed(() -> inspector.counts(id));
                require(!counts.value().isEmpty(), "The recording captured no changes.");
                sample("recording", "open-counts", depth + requests, branches, counts.nanos());
                for (int i = 0; i < 12; i++) {
                    var again = timed(() -> inspector.counts(id));
                    require(again.value().equals(counts.value()), "Recording counts changed on repeat.");
                    sample("recording", "repeat-counts", depth + requests, branches, again.nanos());
                }
            }
            verify(revision, contents);
        }
    }

    private void run(String mode, int depth) throws Exception {
        if (depth < 10) throw new IllegalArgumentException("Use at least 10 commits.");
        var compact = new ArrayList<>(initial);
        var initialPuts = initial.stream().map(BlockFixtures::put).toList();
        long bytes = initial.stream().mapToLong(node -> BlockLayout.bytes(JSON.toJson(node))).sum();
        emit("meta", "mode", mode, "roots", initial.size(), "nodes", initial.stream().mapToInt(PersistenceBenchmark::nodes).sum(),
                "logicalBytes", bytes, "targetBytes", TARGET, "depthGoal", depth, "engine", engineVersion(),
                "java", System.getProperty("java.version"));
        storage("empty", 0, 0);
        var setup = timed(() -> store.initialize(repo, initialPuts));
        main = setup.value().id();
        sample("seed", "initialize", 0, 1, setup.nanos());
        revisions.add(setup.value().head());
        verify(revisions.getFirst(), initial);
        storage("seeded", 0, 1);
        int mainSamples = mode.equals("scale") ? 16 : 32;
        reads("history", revisions.getFirst(), revisions.getFirst(), 0, 1, mainSamples);
        for (int commit = 1; commit <= depth; commit++) {
            var type = mode.equals("scale") ? "small-property" : historyEdit(commit);
            var changes = mode.equals("scale") ? editScale(compact, commit) : edit(compact, type, commit);
            var published = timedPublish(main, revisions.getLast(), type, changes);
            revisions.add(published.value().id());
            sample("growth", type, commit, 1, published.nanos());
            if (commit == Math.max(1, depth / 4)) middle = List.copyOf(compact);
            if (commit == depth || commit == 100 || commit == Math.max(1, depth / 4)) {
                verify(published.value().id(), compact);
                verify(revisions.get(commit / 4), commit / 4 == depth / 4 && middle != null ? middle : null);
                reads("history", published.value().id(), revisions.get(commit / 4), commit, 1, mainSamples);
                storage("main", commit, 1);
            }
            if (commit % 100 == 0 || commit == depth) progress("main depth " + commit + "/" + depth);
        }

        if (mode.equals("scale")) {
            concurrent("scale", revisions.getLast(), depth, 1);
        } else {
            branches(compact, depth);
            storage("branched", depth, FANOUT + 1);
            concurrent("branched", revisions.getLast(), depth, FANOUT + 1);
            shapes();
            merges(depth);
        }
        emit("complete", "mode", mode, "depth", depth);
        progress("complete");
    }

    private void branches(List<Node> headState, int depth) throws Exception {
        var oldIndex = depth / 4;
        String last = revisions.getLast(), old = revisions.get(oldIndex);
        String tip = null;
        for (int fork = 1; fork <= FANOUT; fork++) {
            boolean fromHistory = fork % 2 == 1;
            String parent = fromHistory ? old : last;
            String label = "topic-%02d".formatted(fork);
            var state = new ArrayList<>(fromHistory ? middle : headState);
            var created = timed(() -> store.createBranch(repo.id(), label, parent));
            sample("fork", fromHistory ? "from-history" : "from-head", depth, fork, created.nanos());
            tip = created.value().head();
            for (int index = 1; index <= COMMITS_PER_BRANCH; index++) {
                var type = index % 4 == 0 ? "wide-property" : "small-property";
                var changes = edit(state, type, 100_000 + fork * 100 + index);
                var published = timedPublish(created.value().id(), tip, type, changes);
                sample("branch-commit", type, depth, fork + 1, published.nanos());
                tip = published.value().id();
            }
            if (fork == 8 || fork == FANOUT) {
                verify(tip, state);
                reads("branches", last, tip, depth, fork + 1, 32);
                storage("branch-checkpoint", depth, fork + 1);
                progress("checked " + fork + " diverged topic branches");
            }
        }
        verify(last, headState);
        verify(old, middle);
    }

    private void shapes() throws SQLException {
        var state = new ArrayList<>(initial);
        var branch = store.createBranch(repo.id(), "shape-workloads", revisions.getFirst());
        String current = branch.head();
        int offset = 300_000;
        for (String kind : SHAPES) {
            for (int index = 0; index < 36; index++) {
                if (kind.equals("early-insertion") && state.get(STRUCTURAL).children().getFirst().node().id().equals("inserted-first")) {
                    current = timedPublish(branch.id(), current, "Remove inserted sibling", edit(state, kind, offset + index)).value().id();
                }
                var changes = edit(state, kind, offset + index);
                var before = current;
                var published = timedPublish(branch.id(), before, kind, changes);
                current = published.value().id();
                if (index >= 4) sample("shape", kind, 0, FANOUT + 2, published.nanos());
                if (index >= 4 && index < 8) {
                    var payload = payload(before, current);
                    emit("payload", "operation", kind, "rows", payload.rows(), "bytes", payload.bytes());
                }
            }
            offset += 1000;
        }
        verify(current, state);
        progress("measured seven edit shapes");
    }

    private void reads(String scenario, String head, String other, int depth, int branches, int samples) {
        if (branches > 1) require(store.branches(repo.id()).size() == branches, "Unexpected branch count.");
        var ops = new ArrayList<>(List.of(
                new ReadOp("branch-list", () -> store.branches(repo.id())),
                new ReadOp("root-page", () -> store.roots(repo.id(), head, 0, 25)),
                new ReadOp("history-first-page", () -> store.history(repo.id(), head, 0, 25)),
                new ReadOp("history-oldest-page", () -> store.history(repo.id(), head, Math.max(0, depth - 24), 25)),
                new ReadOp("head-snapshot", () -> store.snapshot(repo.id(), head)),
                new ReadOp(scenario.equals("branches") ? "topic-snapshot" : "historical-snapshot", () -> store.snapshot(repo.id(), other))));
        for (int index = -3; index < samples; index++) {
            for (int j = 0; j < ops.size(); j++) {
                var work = ops.get(Math.floorMod(index + j, ops.size()));
                var value = timed(work.action());
                if (index >= 0) sample(scenario, work.name(), depth, branches, value.nanos());
            }
        }
    }

    private void concurrent(String scenario, String revision, int depth, int branches) throws Exception {
        for (var op : List.of(new ReadOp("root-page", () -> store.roots(repo.id(), revision, 0, 25)),
                new ReadOp("head-snapshot", () -> store.snapshot(repo.id(), revision)))) {
            op.action().get();
            var gate = new CountDownLatch(1);
            var ready = new CountDownLatch(4);
            var work = new ArrayList<Callable<List<Long>>>();
            int requests = scenario.equals("scale") ? 6 : 10;
            for (int thread = 0; thread < 4; thread++) {
                work.add(() -> {
                    ready.countDown();
                    gate.await();
                    var samples = new ArrayList<Long>();
                    for (int index = 0; index < requests; index++) samples.add(timed(op.action()).nanos());
                    return samples;
                });
            }
            try (var pool = Executors.newFixedThreadPool(4)) {
                var jobs = work.stream().map(pool::submit).toList();
                ready.await();
                long begin = System.nanoTime();
                gate.countDown();
                var samples = new ArrayList<Long>();
                for (var job : jobs) samples.addAll(job.get());
                long elapsed = System.nanoTime() - begin;
                for (long value : samples) sample(scenario + "-concurrent", op.name(), depth, branches, value);
                emit("throughput", "scenario", scenario, "operation", op.name(), "clients", 4, "requests", samples.size(), "nanos", elapsed);
            }
        }
    }

    private void merges(int depth) {
        if (profile.equals("postgres")) {
            emit("unsupported", "operation", "merge");
            return;
        }
        String base = revisions.getLast();
        for (int index = 0; index < 14; index++) {
            for (boolean conflict : new boolean[]{false, true}) {
                String kind = conflict ? "competing-value" : "independent-roots";
                var left = store.createBranch(repo.id(), "merge-l-" + index + "-" + kind, base);
                var right = store.createBranch(repo.id(), "merge-r-" + index + "-" + kind, base);
                // Each measured merge starts from the same mature base and has one edit on each side.
                Node leftPrior = tree(store, repo.id(), base, initial.get(0).id());
                Node rightPrior = conflict ? leftPrior : tree(store, repo.id(), base, initial.get(1).id());
                var leftRoot = rename(leftPrior, "merge-left");
                var rightRoot = rename(rightPrior, "merge-right");
                var a = publish(store, repo.id(), left.id(), left.head(), "Merge left", leftRoot);
                var b = publish(store, repo.id(), right.id(), right.head(), "Merge right", rightRoot);
                String target = a.id();
                long start = System.nanoTime();
                try {
                    var merge = store.merge(repo.id(), left.id(), a.id(), right.id(), b.id(), "Benchmark merge");
                    long elapsed = System.nanoTime() - start;
                    require(!conflict, "A competing property edit should be rejected.");
                    target = merge.id();
                    require(merge.parents().equals(List.of(a.id(), b.id())), "Merge parents differ.");
                    require(tree(store, repo.id(), target, leftRoot.id()).equals(leftRoot)
                            && tree(store, repo.id(), target, rightRoot.id()).equals(rightRoot), "Merge lost a change.");
                    if (index >= 2) sample("merge", kind, depth, FANOUT + 4, elapsed);
                } catch (Problem problem) {
                    long elapsed = System.nanoTime() - start;
                    require(conflict && problem.status == 409 && store.branch(repo.id(), left.id()).head().equals(target),
                            "Merge failed or changed the competing branch head: " + problem.getMessage());
                    if (index >= 2) sample("merge", kind, depth, FANOUT + 4, elapsed);
                }
                store.deleteBranch(repo.id(), right.id(), b.id());
                store.deleteBranch(repo.id(), left.id(), target);
            }
        }
        progress("verified successful and conflicting merges");
    }

    private static List<Node> historyCorpus() {
        var result = new ArrayList<Node>();
        for (int i = 0; i < SMALL; i++) result.add(flat("small-%02d".formatted(i), 4, 110));
        for (int i = 0; i < MEDIUM; i++) result.add(flat("medium-%02d".formatted(i), 24, 170));
        for (int i = 0; i < 3; i++) result.add(flat("wide-" + i, 100, 430));
        result.add(large());
        result.add(deep(1));
        result.add(text(node("large-property", 0, List.of()), 42));
        return List.copyOf(result);
    }

    private static List<Node> scaleCorpus() {
        var result = new ArrayList<Node>();
        for (int i = 0; i < 2000; i++) result.add(flat("scale-%04d".formatted(i), 3, 96));
        return List.copyOf(result);
    }

    private static Node flat(String id, int count, int padding) {
        var children = new ArrayList<Child>();
        for (int index = 0; index < count; index++) {
            children.add(child(node(id + "-child-%03d".formatted(index), padding + (index % 4) * 30, List.of())));
        }
        return node(id, 42, children);
    }

    private static Node text(Node node, int seed) {
        byte[] data = new byte[48 * 1024];
        new SplittableRandom(seed).nextBytes(data);
        String value = Base64.getEncoder().encodeToString(data);
        var properties = node.properties().stream().map(p -> p.feature().name().equals("text") ? new Property(p.feature(), value) : p).toList();
        return new Node(node.id(), node.concept(), properties, node.references(), node.children());
    }

    private static String historyEdit(int index) {
        if (index % 50 == 0) return "oversized-property";
        int match = index % 25;
        if (match < 18) return "small-property";
        if (match < 21) return "wide-property";
        return switch (match) {
            case 21 -> "deep-property";
            case 22 -> "early-insertion";
            case 23 -> "subtree-move";
            default -> "batch-12";
        };
    }

    private static List<Store.Change> edit(List<Node> state, String type, int seed) {
        return edit(state, type, seed, seed);
    }

    private static List<Store.Change> edit(List<Node> state, String type, int seed, int valueSeed) {
        var result = new ArrayList<Store.Change>();
        String value = "value-%08d".formatted(valueSeed);
        switch (type) {
            case "small-property" -> changeChild(state, (seed * 17) % SMALL, seed, value, result);
            case "wide-property" -> changeChild(state, WIDE, seed, value, result);
            case "deep-property" -> replace(state, DEEP, update(state.get(DEEP), "deep-40", leaf -> rename(leaf, value)), result);
            case "oversized-property" -> replace(state, LARGE, text(state.get(LARGE), seed), result);
            case "early-insertion" -> {
                var root = state.get(STRUCTURAL);
                var siblings = new ArrayList<>(root.children());
                if (siblings.getFirst().node().id().equals("inserted-first")) siblings.removeFirst();
                else siblings.addFirst(child(rename(node("inserted-first", 240, List.of()), value)));
                replace(state, STRUCTURAL, children(root, siblings), result);
            }
            case "subtree-move" -> {
                boolean moved = state.get(NESTED).children().getFirst().node().children().size() == 2;
                replace(state, NESTED, moved ? large() : movedSubtree(), result);
            }
            case "batch-12" -> {
                for (int j = 0; j < 12; j++) changeChild(state, (seed + j * 4) % SMALL, seed + j, value, result);
            }
            default -> throw new IllegalArgumentException(type);
        }
        return result;
    }

    private static List<Store.Change> editScale(List<Node> state, int seed) {
        var result = new ArrayList<Store.Change>();
        changeChild(state, (seed * 37) % state.size(), seed, "scale-edit-" + seed, result);
        return result;
    }

    private static void changeChild(List<Node> state, int index, int seed, String value, List<Store.Change> changes) {
        var root = state.get(index);
        var children = new ArrayList<>(root.children());
        int slot = seed % children.size();
        var child = children.get(slot);
        children.set(slot, new Child(child.role(), rename(child.node(), value)));
        replace(state, index, children(root, children), changes);
    }

    private static void replace(List<Node> state, int index, Node node, List<Store.Change> changes) {
        require(!state.get(index).equals(node), "Benchmark requested a no-op change.");
        state.set(index, node);
        changes.add(put(node));
    }

    private static int nodes(Node root) {
        return 1 + root.children().stream().mapToInt(child -> nodes(child.node())).sum();
    }

    private void verify(String revision, List<Node> intended) {
        var snapshot = store.snapshot(repo.id(), revision).stream().map(Root::tree)
                .sorted(Comparator.comparing(Node::id)).toList();
        require(snapshot.size() == initial.size(), "Snapshot root count differs at " + revision);
        if (intended != null) {
            require(snapshot.equals(intended.stream().sorted(Comparator.comparing(Node::id)).toList()), "Tree reconstruction differs at " + revision);
        }
    }

    String engineVersion() {
        return dolt ? nativeDb.read(c -> DoltDatabase.first(c, "SELECT DOLT_VERSION()", r -> r.getString(1)))
                : pg.read(c -> {
                    try (var query = prepare(c, "SHOW server_version"); var rows = query.executeQuery()) {
                        rows.next();
                        return rows.getString(1);
                    }
                });
    }

    void storage(String stage, int depth, int branches) throws Exception {
        long bytes;
        if (dolt) {
            Path database = Path.of(System.getenv("BENCH_DOLT_DATA"), name, ".dolt", "noms");
            try (var files = Files.walk(database)) {
                bytes = files.filter(Files::isRegularFile).mapToLong(path -> path.toFile().length()).sum();
            }
        } else {
            bytes = pg.read(c -> {
                try (var query = prepare(c, "SELECT pg_database_size(current_database())"); var rows = query.executeQuery()) {
                    rows.next();
                    return rows.getLong(1);
                }
            });
        }
        emit("storage", "stage", stage, "depth", depth, "branches", branches, "bytes", bytes);
    }

    Payload payload(String before, String after) {
        if (dolt) {
            return nativeDb.read(c -> countPayload(c, blocks
                    ? "SELECT to_payload FROM DOLT_DIFF(?, ?, 'node_blocks') WHERE to_payload IS NOT NULL"
                    : "SELECT to_tree FROM DOLT_DIFF(?, ?, 'roots') WHERE to_tree IS NOT NULL", before, after));
        }
        return pg.read(c -> countPayload(c, blocks
                ? "SELECT p.payload FROM mpslab.commit_blocks b JOIN mpslab.block_versions p ON p.repo_id=b.repo_id AND p.hash=b.version_hash WHERE b.commit_id=?"
                : "SELECT p.tree FROM mpslab.commit_roots b JOIN mpslab.root_versions p ON p.repo_id=b.repo_id AND p.hash=b.version_hash WHERE b.commit_id=?",
                UUID.fromString(after)));
    }

    private Payload countPayload(Connection c, String sql, Object... parameters) throws SQLException {
        try (var query = prepare(c, sql, parameters); var rows = query.executeQuery()) {
            long bytes = 0;
            int count = 0;
            while (rows.next()) {
                String payload = rows.getString(1);
                bytes += BlockLayout.bytes(blocks ? BlockLayout.Block.parse(payload).json() : JSON.toJson(JSON.fromJson(payload, Node.class)));
                count++;
            }
            return new Payload(count, bytes);
        }
    }

    Timed<Commit> timedPublish(String branch, String head, String type, List<Store.Change> changes) {
        var result = timed(() -> store.publish(repo.id(), branch, head, type, changes.size(), changes));
        require(!result.value().id().equals(head), "A measured edit produced no revision.");
        return result;
    }

    static <T> Timed<T> timed(Supplier<T> operation) {
        long start = System.nanoTime();
        T value = operation.get();
        return new Timed<>(value, System.nanoTime() - start);
    }

    void sample(String scenario, String operation, int depth, int branches, long nanos) {
        emit("sample", "scenario", scenario, "operation", operation, "depth", depth, "branches", branches, "nanos", nanos);
    }

    void emit(String type, Object... fields) {
        var record = new LinkedHashMap<String, Object>();
        record.put("type", type);
        record.put("profile", profile);
        for (int index = 0; index < fields.length; index += 2) record.put((String)fields[index], fields[index + 1]);
        out.println(JSON.toJson(record));
    }

    void progress(String message) {
        out.flush();
        System.out.println(profile + " " + message);
    }
}
