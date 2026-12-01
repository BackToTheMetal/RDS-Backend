package testbed.server;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static testbed.shared.NodeCodec.NAME;
import static testbed.shared.NodeCodec.feature;
import static testbed.shared.Wire.*;

final class Workloads implements AutoCloseable {
    private static final int ROOTS_PER_CHUNK = 200;
    private static final int QUEUE_SIZE = 8;
    private static final int FINISHED_LIMIT = 256;

    enum Kind { ROOTS, COMMITS }
    record Job(String id, String kind, String status, int total, int completed, int commits, long edits, String error, String seed) {
        Job progress(int completed, int commits, long edits) {
            return new Job(id, kind, status, total, completed, commits, edits, null, seed);
        }

        Job finish(String failure) {
            return new Job(id, kind, failure == null ? "COMPLETED" : "FAILED", total, completed, commits, edits, failure, seed);
        }
    }
    private record Plan(WorkingCopies.Key branch, Draft draft, Job job, Kind kind, int editsPerCommit, long seed) {}

    private final Store store;
    private final WorkingCopies copies;
    private final AgreementRuntime runtime;
    private final AgreementEditing editing;
    private final AgreementSamples samples;
    private final Map<String, Job> jobs = new ConcurrentHashMap<>();
    private final ArrayDeque<String> finished = new ArrayDeque<>();
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(QUEUE_SIZE), Thread.ofPlatform().name("testbed-workloads").daemon().factory());

    Workloads(Store store, WorkingCopies copies, AgreementRuntime runtime, AgreementEditing editing, AgreementSamples samples) {
        this.store = store;
        this.copies = copies;
        this.runtime = runtime;
        this.editing = editing;
        this.samples = samples;
    }

    Job start(WorkingCopies.Key branch, Draft draft, Kind kind, int total, int changes, String requestedSeed) {
        draft.assertAvailable();
        if (draft.hasChanges()) throw Problem.conflict("Commit or discard pending edits before starting a workload.");
        if (kind == Kind.COMMITS && !draft.hasRoots()) throw Problem.conflict("Generate roots before generating commits.");
        long seed = requestedSeed == null || requestedSeed.isBlank() ? new Random().nextLong() : Long.parseLong(requestedSeed);
        String id = UUID.randomUUID().toString();
        var job = new Job(id, kind == Kind.ROOTS ? "roots" : "commits", "RUNNING", total, 0, 0, 0, null, Long.toString(seed));
        var plan = new Plan(branch, draft, job, kind, changes, seed);
        jobs.put(id, job);
        draft.setBusy(true);
        try {
            worker.execute(() -> run(plan));
        } catch (RejectedExecutionException e) {
            draft.setBusy(false);
            jobs.remove(id);
            throw new Problem(503, "The workload queue is full or shutting down. Retry shortly.");
        }
        return job;
    }

    Job job(String id) {
        Job job = jobs.get(id);
        if (job == null) throw Problem.missing("Workload was not found.");
        return job;
    }

    private void run(Plan plan) {
        String id = plan.job().id();
        String failure = "The workload stopped unexpectedly.";
        try {
            if (plan.kind() == Kind.ROOTS) generateRoots(plan);
            else generateCommits(plan);
            failure = null;
        } catch (RuntimeException e) {
            failure = e.getMessage() == null ? e.toString() : e.getMessage();
            if (plan.kind() == Kind.ROOTS) {
                failure = "Staged " + job(id).completed() + " of " + plan.job().total() + " roots before the workload stopped. " + failure;
                jobs.put(id, plan.job());
            }
            if (!(e instanceof Problem)) e.printStackTrace(System.err);
        } finally {
            try {
                if (!worker.isShutdown()) copies.onBranch(plan.branch(), branch -> {
                    if (branch.existing() == plan.draft()) plan.draft().setBusy(false);
                    return null;
                });
            } finally {
                jobs.put(id, job(id).finish(failure));
                finished.addLast(id);
                if (finished.size() > FINISHED_LIMIT) jobs.remove(finished.removeFirst());
            }
        }
    }

    private void generateRoots(Plan plan) {
        WorkingCopies.Key key = plan.branch();
        Job job = plan.job();
        var repository = copies.active(() -> store.repository(key.repository()));
        var roots = new ArrayList<Store.Change>(job.total());
        for (int start = 0; start < job.total(); start += ROOTS_PER_CHUNK) {
            checkRunning();
            int from = start;
            int end = Math.min(from + ROOTS_PER_CHUNK, job.total());
            roots.addAll(copies.active(() -> samples.generatedRoots(repository, from, end, job.id())));
            jobs.put(job.id(), job.progress(end, 0, end));
        }
        copies.onBranch(key, branch -> {
            checkRunning();
            store.publish(key.repository(), key.branch(), plan.draft().head(), "Generate " + job.total() + " Agreement roots", roots.size(), roots);
            branch.invalidate();
            return null;
        });
        jobs.put(job.id(), job.progress(job.total(), 1, roots.size()));
    }

    private void generateCommits(Plan plan) {
        var random = new Random(plan.seed());
        WorkingCopies.Key key = plan.branch();
        Job job = plan.job();
        for (int i = 1; i <= job.total(); i++) {
            int number = i;
            copies.onBranch(key, branch -> {
                checkRunning();
                Draft draft = plan.draft();
                draft.checkHead(branch.current().head());
                List<Edit> batch = renames(draft.allSummaries(), plan.editsPerCommit(), random);
                try {
                    List<Edit> accepted = runtime.write(() -> draft.apply(editing, batch));
                    if (accepted.size() != batch.size()) throw new IllegalStateException("The workload did not produce the requested effective edits.");
                    List<Store.Change> delta = runtime.read(draft::delta);
                    var commit = store.publish(key.repository(), key.branch(), draft.head(), "Generated commit " + number + " of " + job.total(), accepted.size(), delta);
                    draft.published(commit.id(), accepted);
                } catch (RuntimeException e) {
                    runtime.write(() -> { draft.rollbackExperiment(); return null; });
                    throw e;
                }
                return null;
            });
            jobs.put(job.id(), job.progress(i, i, (long) i * plan.editsPerCommit()));
        }
    }

    private static List<Edit> renames(List<RootSummary> roots, int changes, Random random) {
        var available = new ArrayList<>(roots);
        Collections.shuffle(available, random);
        List<Edit> batch = new ArrayList<>(changes);
        Map<String, String> proposedNames = new HashMap<>();
        for (int j = 0; j < changes; j++) {
            var root = available.get(j % available.size());
            String next;
            do {
                next = "Plan " + Long.toUnsignedString(random.nextLong(), 36);
            } while (next.equals(root.label()) || next.equals(proposedNames.get(root.id())));
            proposedNames.put(root.id(), next);
            batch.add(Edit.property(root.id(), feature(NAME), next));
        }
        return batch;
    }

    private static void checkRunning() {
        if (Thread.currentThread().isInterrupted()) throw new Problem(503, "The workload was interrupted during shutdown.");
    }

    @Override public void close() { worker.shutdownNow(); }
}
