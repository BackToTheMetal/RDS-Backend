package testbed.server;

import java.util.List;
import java.util.UUID;
import java.util.function.BiFunction;

import static testbed.server.AgreementEditing.required;
import static testbed.shared.Wire.*;

final class Workspace implements AutoCloseable {
    record Setup(String repository, Branch branch) {}

    private static final String DEMO = "Agreement Demo";
    private final Store store;
    private final AgreementRuntime runtime;
    private final AgreementEditing editing;
    private final AgreementSamples samples;
    private final WorkingCopies copies;
    private final CommittedViews committed;
    private final Workloads workloads;

    Workspace(Store store, AgreementRuntime runtime) {
        this.store = store;
        this.runtime = runtime;
        editing = new AgreementEditing(runtime);
        samples = new AgreementSamples(runtime, editing);
        copies = new WorkingCopies(store, runtime);
        committed = new CommittedViews(store, runtime, editing);
        workloads = new Workloads(store, copies, runtime, editing, samples);
    }

    List<Repository> repositories() { return copies.active(store::repositories); }
    List<Branch> branches(String repo) { return copies.active(() -> store.branches(repo)); }
    Commit commit(String repo, String commit) { return copies.active(() -> store.commit(repo, commit)); }

    Page<Commit> commits(String repo, String branch, int offset, int limit) {
        return copies.active(() -> store.history(repo, store.branch(repo, branch).head(), offset, limit));
    }

    Page<RootSummary> branchRoots(String repo, String branch, int offset, int limit) {
        return copies.active(() -> store.roots(repo, store.branch(repo, branch).head(), offset, limit));
    }

    Root branchRoot(String repo, String branch, String root) {
        return copies.active(() -> store.root(repo, store.branch(repo, branch).head(), root));
    }

    Page<RootSummary> committedRoots(String repo, String commit, int offset, int limit) {
        return copies.active(() -> store.roots(repo, commit, offset, limit));
    }

    Root committedRoot(String repo, String commit, String root) {
        return copies.active(() -> store.root(repo, commit, root));
    }

    AgreementEditing.Details committedNode(String repo, String commit, String id) {
        return copies.active(() -> committed.details(repo, commit, id));
    }

    Setup setup() { return copies.active(this::initialize); }

    private synchronized Setup initialize() {
        var repository = store.repositories().stream().filter(r -> r.name().equals(DEMO)).findFirst();
        var candidate = repository.orElseGet(() -> runtime.newRepository(DEMO));
        var branch = store.initialize(candidate, repository.isPresent() ? List.of() : samples.initialRoots(candidate));
        String repo = store.repositories().stream().filter(r -> r.name().equals(DEMO)).findFirst().orElseThrow().id();
        return new Setup(repo, branch);
    }

    int clear() { return copies.reset(committed::close); }

    Branch createBranch(String repo, String name, String commit) {
        return copies.active(() -> store.createBranch(repo, required(name, "Branch name", 120), commit));
    }

    void deleteBranch(String repo, String branch, String expectedHead, boolean discard, String epoch, long revision) {
        var key = key(repo, branch);
        copies.onBranch(key, session -> {
            session.current();
            var draft = session.existing();
            if (draft != null) {
                draft.assertAvailable();
                if (draft.hasChanges()) {
                    if (!discard) throw Problem.conflict("The branch has pending edits. Commit or explicitly discard them before deleting it.");
                    draft.checkRevision(epoch, revision);
                }
            }
            store.deleteBranch(key.repository(), key.branch(), required(expectedHead, "Expected branch head", 36));
            session.invalidate();
            return null;
        });
    }

    State state(String repo, String branch) {
        return withDraft(repo, branch, (current, draft) -> draft.state());
    }

    Feed changes(String repo, String branch, String epoch, long since) {
        return withDraft(repo, branch, (current, draft) -> draft.changes(epoch, since));
    }

    Page<RootSummary> roots(String repo, String branch, int offset, int limit) {
        return withDraft(repo, branch, (current, draft) -> draft.roots(offset, limit));
    }

    Root root(String repo, String branch, String id) {
        return withDraft(repo, branch, (current, draft) -> runtime.read(() -> draft.root(id)));
    }

    AgreementEditing.Details node(String repo, String branch, String id) {
        return withDraft(repo, branch, (current, draft) -> runtime.read(() -> editing.details(draft.model, id)));
    }

    List<AgreementEditing.TargetChoice> targets(String repo, String branch, String id, String link, String query) {
        return withDraft(repo, branch, (current, draft) -> runtime.read(() -> editing.targets(draft.model, id, link, query)));
    }

    Snapshot snapshot(String repo, String branch) {
        return withDraft(repo, branch, (current, draft) -> runtime.read(draft::snapshot));
    }

    BatchResult edit(String repo, String branch, Batch command) {
        var key = key(repo, branch);
        return copies.withSession(key, session -> {
            RootEditPlan plan;
            synchronized (session) {
                Branch current = session.current();
                Draft draft = session.checkout(current);
                BatchResult previous = draft.replay(command);
                if (previous != null) return previous;
                plan = draft.capturePlan(runtime, editing, command, current.head());
                if (plan == null) return acceptEdit(key, current, draft, command, null);
            }
            var prepared = plan.prepare();
            synchronized (session) {
                Branch current = session.current();
                return acceptEdit(key, current, session.checkout(current), command, prepared);
            }
        });
    }

    private BatchResult acceptEdit(WorkingCopies.Key key, Branch current, Draft draft, Batch command, RootEditPlan.Prepared prepared) {
        return draft.accept(runtime, editing, command, current.head(), prepared,
                applied -> store.recordEdits(key.repository(), key.branch(), current.head(), command, applied));
    }

    State discard(String repo, String branch, String epoch, long revision) {
        return copies.onBranch(key(repo, branch), session -> {
            Branch current = session.current();
            Draft draft = session.checkout(current);
            draft.assertAvailable();
            draft.checkRevision(epoch, revision);
            return session.reload(current).state();
        });
    }

    Published publish(String repo, String branch, Publish request) {
        var key = key(repo, branch);
        return copies.onBranch(key, session -> {
            Branch current = session.current();
            Draft draft = session.checkout(current);
            checkWrite(draft, current, request.epoch(), request.revision(), request.head());
            if (!draft.hasChanges()) throw Problem.conflict("There are no pending changes to commit.");
            String message = required(request.message(), "Commit message", 1000);
            List<Store.Change> delta = runtime.read(draft::delta);
            var commit = store.publish(key.repository(), key.branch(), draft.head(), message, Math.toIntExact(draft.state().pendingEdits()), delta);
            draft.published(commit.id(), List.of());
            return new Published(commit, draft.state());
        });
    }

    Merged merge(String repo, String branch, Merge request) {
        var key = key(repo, branch);
        return copies.onBranch(key, session -> {
            Branch current = session.current();
            Draft draft = session.checkout(current);
            checkWrite(draft, current, request.epoch(), request.revision(), request.head());
            if (draft.hasChanges()) throw Problem.conflict("Commit or discard pending changes on the target branch before merging.");
            String source = store.canonicalBranchId(required(request.source(), "Source branch", 120));
            if (source.equals(key.branch())) throw new IllegalArgumentException("Choose a different source branch.");
            String before = draft.head();
            var result = store.mergeWithReport(key.repository(), key.branch(), before, source,
                    required(request.sourceHead(), "Source head", 64), required(request.message(), "Merge message", 1000));
            Commit commit = result.commit();
            boolean alreadyMerged = commit.id().equals(before);
            var report = new MergeReport(alreadyMerged ? "already-merged" : "merged", before, commit.id(), null,
                    result.roots(), List.of());
            State state = alreadyMerged ? draft.state() : session.reload(new Branch(current.id(), current.name(), commit.id())).state();
            return new Merged(commit, state, report);
        });
    }

    List<MergeNode> mergeDetails(String repo, String root, String before, String after, String target) {
        return copies.active(() -> {
            Root left = store.findRoot(repo, before, root);
            Root right = store.findRoot(repo, after, root);
            Root current = target == null ? null : store.findRoot(repo, target, root);
            if (left == null && right == null && current == null) throw Problem.missing("Root was not found in these revisions.");
            return MergeDiff.nodes(root, left, right, current, target != null);
        });
    }

    Workloads.Job generate(String repo, String branch, Workloads.Kind kind, int total, int changes, String seed) {
        var key = key(repo, branch);
        return copies.onBranch(key, session -> {
            Draft draft = session.checkout(session.current());
            return workloads.start(key, draft, kind, total, changes, seed);
        });
    }

    Workloads.Job job(String id) { return workloads.job(id); }

    private <T> T withDraft(String repo, String branch, BiFunction<Branch, Draft, T> action) {
        return copies.onBranch(key(repo, branch), session -> {
            Branch current = session.current();
            return action.apply(current, session.checkout(current));
        });
    }

    private WorkingCopies.Key key(String repo, String branch) {
        return new WorkingCopies.Key(UUID.fromString(repo).toString(), store.canonicalBranchId(branch));
    }

    private static void checkWrite(Draft draft, Branch current, String epoch, long revision, String head) {
        draft.assertAvailable();
        draft.checkRevision(epoch, revision);
        draft.checkHead(head);
        draft.checkHead(current.head());
    }

    @Override public void close() {
        workloads.close();
        try (committed; copies) {
            // Close the working copies first to exclude requests before disposing historical views.
        }
    }
}
