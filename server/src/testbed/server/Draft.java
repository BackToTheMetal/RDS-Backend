package testbed.server;

import org.jetbrains.mps.openapi.model.SNode;
import testbed.shared.MemoryModel;
import testbed.shared.ModelTree;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Consumer;

import static testbed.shared.NodeCodec.id;
import static testbed.shared.NodeCodec.parseId;
import static testbed.shared.NodeCodec.persistence;
import static testbed.shared.Wire.*;

/** Owned by one branch. Access to MPS nodes also requires the runtime's model lock. */
final class Draft {
    private static final int HISTORY_LIMIT = 256;
    private static final Comparator<RootSummary> ROOT_ORDER = Comparator.comparing(RootSummary::folder)
            .thenComparing(RootSummary::label).thenComparing(RootSummary::id);
    private record Receipt(Batch request, BatchResult result) {}
    private record RootUpdate(String id, Root before, Root after, RootSummary summary) {}
    private record AppliedEdits(Map<String, Root> originals, List<RootUpdate> updates, List<Edit> edits) {}

    private final RevisionModel view;
    final MemoryModel model;
    private final String epoch = UUID.randomUUID().toString();
    private final Map<String, Root> beforeCommit = new HashMap<>();
    private final Map<String, Long> rootRevisions = new HashMap<>();
    private final Map<String, RootSummary> summaries = new HashMap<>();
    private final TreeSet<RootSummary> sortedRoots = new TreeSet<>(ROOT_ORDER);
    private final LinkedHashMap<UUID, Receipt> receipts = new LinkedHashMap<>();
    private final ArrayDeque<BatchResult> feed = new ArrayDeque<>();
    private String head;
    private long revision;
    private long lastPublication;
    private long pending;
    private boolean busy;

    Draft(RevisionModel view, String head) {
        this.view = view;
        model = view.model;
        this.head = head;
        for (SNode root : model.getRootNodes()) updateSummary(id(root), ModelTree.summary(root));
    }

    State state() { return new State(epoch, revision, head, pending, beforeCommit.size(), busy); }
    String head() { return head; }
    boolean busy() { return busy; }
    boolean hasRoots() { return !summaries.isEmpty(); }
    void setBusy(boolean busy) { this.busy = busy; }
    boolean hasChanges() { return !beforeCommit.isEmpty(); }
    void close() { view.close(); }

    Page<RootSummary> roots(int offset, int limit) {
        return Page.of(sortedRoots.stream().skip(offset).limit(limit + 1L).toList(), offset, limit);
    }

    List<RootSummary> allSummaries() { return List.copyOf(sortedRoots); }

    Snapshot snapshot() {
        var roots = summaries.keySet().stream().sorted().map(this::root).toList();
        return new Snapshot(persistence().asString(model.getReference()), state(), roots);
    }

    Root root(String root) {
        SNode node = lookup(root);
        if (node == null || node.getParent() != null) throw Problem.missing("Root was not found in this revision.");
        return ModelTree.capture(node);
    }

    Feed changes(String fromEpoch, long since) {
        boolean reload = (fromEpoch != null && !epoch.equals(fromEpoch)) || since > revision
                || since < retainedBase();
        return new Feed(state(), reload ? List.of() : feed.stream().filter(e -> e.state().revision() > since).toList(), reload);
    }

    BatchResult replay(Batch command) {
        Receipt receipt = receipts.get(batchId(command));
        if (receipt == null) return null;
        if (!receipt.request().equals(command)) throw Problem.conflict("This batch ID was already used for a different request.");
        return receipt.result();
    }

    RootEditPlan capturePlan(AgreementRuntime runtime, AgreementEditing editing, Batch command, String currentHead) {
        if (!command.allowRebase() || command.edits().isEmpty()
                || command.edits().stream().anyMatch(edit -> !"property".equals(edit.kind()) && !"folder".equals(edit.kind()))) {
            return null;
        }
        assertAvailable();
        checkEditBase(command);
        checkHead(currentHead);
        return runtime.read(() -> {
            var roots = new LinkedHashMap<String, Root>();
            var operations = new ArrayList<RootEditPlan.Operation>();
            for (Edit requested : command.edits()) {
                SNode node = lookup(requested.node());
                if (node == null) {
                    if (command.revision() != revision) throw Problem.conflict("Node " + requested.node() + " is no longer in the draft. Refresh it before retrying.");
                    throw new IllegalArgumentException("Node " + requested.node() + " was not found in the draft.");
                }
                Edit edit = editing.rootLocalEdit(node, requested);
                if (edit == null) return null;
                SNode root = node.getContainingRoot();
                String rootId = id(root);
                checkRootRevision(rootId, command.revision());
                roots.computeIfAbsent(rootId, ignored -> ModelTree.capture(root));
                var path = new ArrayList<String>();
                for (SNode child = node; child != root; child = child.getParent()) path.addFirst(id(child));
                operations.add(new RootEditPlan.Operation(rootId, List.copyOf(path), edit));
            }
            return new RootEditPlan(Map.copyOf(roots), List.copyOf(operations));
        });
    }

    BatchResult accept(AgreementRuntime runtime, AgreementEditing editing, Batch command, String currentHead,
                       RootEditPlan.Prepared prepared, Consumer<List<Edit>> record) {
        BatchResult previous = replay(command);
        if (previous != null) return previous;
        assertAvailable();
        if (prepared == null) {
            checkRevision(command.epoch(), command.revision());
        } else {
            checkEditBase(command);
            for (String root : prepared.originals().keySet()) checkRootRevision(root, command.revision());
        }
        checkHead(currentHead);
        // The branch session keeps the draft private while the database write runs outside the MPS lock.
        var applied = runtime.write(() -> prepared == null ? applyEdits(editing, command.edits()) : applyPrepared(prepared));
        try {
            record.accept(applied.edits());
        } catch (RuntimeException failure) {
            runtime.write(() -> { restore(applied.originals()); return null; });
            throw failure;
        }
        List<Edit> accepted = finish(applied);
        List<String> touchedRoots = List.of();
        if (!accepted.isEmpty()) {
            revision++;
            touchedRoots = applied.originals().keySet().stream().sorted().toList();
            for (String root : touchedRoots) rootRevisions.put(root, revision);
        }
        var result = new BatchResult(command.id(), state(), accepted, touchedRoots);
        receipts.put(batchId(command), new Receipt(command, result));
        if (receipts.size() > HISTORY_LIMIT) receipts.pollFirstEntry();
        if (!accepted.isEmpty()) append(result);
        return result;
    }

    List<Edit> apply(AgreementEditing editing, List<Edit> requested) {
        return finish(applyEdits(editing, requested));
    }

    private AppliedEdits applyPrepared(RootEditPlan.Prepared prepared) {
        List<RootUpdate> updates = new ArrayList<>();
        try {
            for (Edit edit : prepared.edits()) {
                if (!ModelTree.apply(model, edit)) throw new IllegalStateException("A prepared edit changed before application.");
            }
            for (var change : prepared.changed().entrySet()) {
                String root = change.getKey();
                updates.add(new RootUpdate(root, prepared.originals().get(root), change.getValue(), ModelTree.summary(lookup(root))));
            }
        } catch (RuntimeException failure) {
            restore(prepared.originals());
            throw failure;
        }
        return new AppliedEdits(prepared.originals(), updates, prepared.edits());
    }

    private AppliedEdits applyEdits(AgreementEditing editing, List<Edit> requested) {
        Map<String, Root> journal = new LinkedHashMap<>();
        List<Edit> accepted = new ArrayList<>();
        List<RootUpdate> updates = new ArrayList<>();
        try {
            for (Edit original : requested) {
                Edit edit = editing.normalize(model, original);
                editing.validate(model, edit);
                if (!edit.kind().equals("add")) {
                    SNode node = ModelTree.require(model, edit.node());
                    remember(journal, id(node.getContainingRoot()));
                }
                if (edit.kind().equals("add") || edit.kind().equals("move")) {
                    if (edit.parent() == null) remember(journal, edit.node());
                    else remember(journal, id(ModelTree.require(model, edit.parent()).getContainingRoot()));
                }
                if (ModelTree.apply(model, edit)) accepted.add(edit);
            }
            for (var touched : journal.entrySet()) {
                String id = touched.getKey();
                SNode root = lookup(id);
                if (root != null && root.getParent() != null) root = null;
                Root after = root == null ? null : ModelTree.capture(root);
                if (!Objects.equals(touched.getValue(), after)) {
                    updates.add(new RootUpdate(id, touched.getValue(), after, root == null ? null : ModelTree.summary(root)));
                }
            }
        } catch (RuntimeException e) {
            restore(journal);
            throw e;
        }
        return new AppliedEdits(journal, updates, List.copyOf(accepted));
    }

    private List<Edit> finish(AppliedEdits applied) {
        for (RootUpdate update : applied.updates()) noteChange(update);
        pending = beforeCommit.isEmpty() ? 0 : pending + applied.edits().size();
        return applied.edits();
    }

    private void restore(Map<String, Root> journal) {
        for (var id : journal.keySet()) {
            SNode node = lookup(id);
            if (node != null && node.getParent() == null) model.removeRootNode(node);
        }
        for (var root : journal.values()) if (root != null) ModelTree.load(model, root);
    }

    private void remember(Map<String, Root> journal, String id) {
        if (journal.containsKey(id)) return;
        SNode root = lookup(id);
        journal.put(id, root != null && root.getParent() == null ? ModelTree.capture(root) : null);
    }

    private void noteChange(RootUpdate update) {
        String id = update.id();
        if (!beforeCommit.containsKey(id)) beforeCommit.put(id, update.before());
        if (Objects.equals(beforeCommit.get(id), update.after())) beforeCommit.remove(id);
        updateSummary(id, update.summary());
    }

    private void updateSummary(String id, RootSummary current) {
        RootSummary previous = summaries.remove(id);
        if (previous != null) sortedRoots.remove(previous);
        if (current == null) return;
        summaries.put(id, current);
        sortedRoots.add(current);
    }

    List<Store.Change> delta() {
        return beforeCommit.keySet().stream().sorted().map(id -> {
            RootSummary summary = summaries.get(id);
            return summary == null ? Store.Change.remove(id) : Store.Change.put(summary, root(id).tree());
        }).toList();
    }

    void published(String commit, List<Edit> changes) {
        List<String> touchedRoots = changes.isEmpty() ? List.of() : beforeCommit.keySet().stream().sorted().toList();
        head = commit;
        beforeCommit.clear();
        rootRevisions.clear();
        pending = 0;
        lastPublication = ++revision;
        append(new BatchResult(null, state(), changes, touchedRoots));
    }

    void rollbackExperiment() {
        Map<String, Root> journal = new HashMap<>(beforeCommit);
        restore(journal);
        for (var original : journal.entrySet()) {
            updateSummary(original.getKey(), original.getValue() == null ? null : ModelTree.summary(lookup(original.getKey())));
        }
        beforeCommit.clear();
        pending = 0;
    }

    void checkRevision(String expectedEpoch, long expectedRevision) {
        if (!epoch.equals(expectedEpoch) || revision != expectedRevision) {
            throw Problem.conflict("The working copy changed. Refresh it before retrying the edit.");
        }
    }

    private void checkEditBase(Batch command) {
        if (!epoch.equals(command.epoch()) || command.revision() > revision
                || command.revision() < lastPublication || command.revision() < retainedBase()) {
            throw Problem.conflict("The working copy changed. Refresh it before retrying the edit.");
        }
    }

    private void checkRootRevision(String root, long base) {
        if (rootRevisions.getOrDefault(root, 0L) > base) {
            throw Problem.conflict("Root " + root + " changed since this edit was prepared. Refresh it before retrying.");
        }
    }

    private long retainedBase() { return feed.isEmpty() ? revision : feed.getFirst().state().revision() - 1; }

    private static UUID batchId(Batch command) {
        if (command.id() == null) throw new IllegalArgumentException("Batch ID is required.");
        return UUID.fromString(command.id());
    }

    void checkHead(String expected) {
        if (!head.equals(expected)) throw Problem.conflict("The branch head changed. Refresh or discard the working copy before retrying.");
    }

    void assertAvailable() {
        if (busy) throw new Problem(423, "A workload is running on this branch.");
    }

    private SNode lookup(String id) { return model.getNode(parseId(id)); }

    private void append(BatchResult entry) {
        feed.addLast(entry);
        if (feed.size() > HISTORY_LIMIT) feed.removeFirst();
    }
}
