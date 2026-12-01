package testbed.plugin;

import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.fileEditor.FileEditorProvider;
import com.intellij.openapi.fileEditor.ex.FileEditorProviderManager;
import jetbrains.mps.ide.editor.MPSFileNodeEditor;
import jetbrains.mps.ide.project.ProjectHelper;
import jetbrains.mps.nodefs.NodeVirtualFileSystem;
import jetbrains.mps.openapi.editor.Editor;
import jetbrains.mps.project.ModuleId;
import jetbrains.mps.project.Project;
import jetbrains.mps.project.Solution;
import jetbrains.mps.project.structure.modules.Dependency;
import jetbrains.mps.project.structure.modules.SolutionDescriptor;
import jetbrains.mps.smodel.adapter.structure.MetaAdapterFactory;
import org.jetbrains.mps.openapi.model.SModelReference;
import org.jetbrains.mps.openapi.module.ModelAccess;
import org.jetbrains.mps.openapi.module.SModule;
import testbed.shared.MemoryModel;
import testbed.shared.ModelTree;

import javax.swing.SwingUtilities;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static testbed.shared.NodeCodec.*;
import static testbed.shared.Wire.*;

/** Session state lives on the EDT. Only the worker makes HTTP calls. */
final class SyncSession implements Disposable {
    private static final List<String> LANGUAGES = List.of("jetbrains.mps.samples.agreementLanguage", "jetbrains.mps.samples.formulaLanguage");
    private static final String DECLARATIONS = "r:00000000-0000-4000-0000-011c8959040b(jetbrains.mps.samples.agreementLanguage.declarations)";

    record Connection(SyncClient client, String repo, String branch, String label) {
        String path() { return SyncClient.path(repo, branch); }
    }
    record Status(String message, State server, int queued, boolean blocked, boolean connected, boolean loading) {}
    record Recovery(String url, String repository, String branch, State checkpoint, List<RecoveryBatch> batches) {}
    record RecoveryBatch(String id, Batch sent, List<Edit> edits) {}
    private static final class Pending {
        final String id = UUID.randomUUID().toString();
        final List<Edit> edits;
        Batch request;
        Pending(List<Edit> edits) { this.edits = edits; }
    }
    private record Step(Connection connection, State checkpoint, Pending send, String commit) {}

    private final Project project;
    private final ModelAccess access;
    private final Consumer<Status> statusListener;
    private final Consumer<List<RootSummary>> rootsListener;
    private final ScheduledExecutorService worker = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(task -> {
        var thread = new Thread(task, "MPS persistence testbed sync");
        thread.setDaemon(true);
        return thread;
    });
    private final ArrayDeque<Pending> pending = new ArrayDeque<>();
    private Connection connection;
    private State state;
    private MemoryModel model;
    private Solution module;
    private CommandCapture capture;
    private boolean blocked;
    private boolean loading;
    private volatile boolean applying;
    private volatile boolean disposed;
    private String commit;
    private String message = "Choose a backend and load a branch.";
    private long localVersion;

    SyncSession(Project project, Consumer<Status> statusListener, Consumer<List<RootSummary>> rootsListener) {
        this.project = project;
        this.access = project.getModelAccess();
        this.statusListener = statusListener;
        this.rootsListener = rootsListener;
        worker.scheduleWithFixedDelay(this::tick, 450, 700, TimeUnit.MILLISECONDS);
    }

    <T> void fetch(Callable<T> task, Consumer<T> success, Consumer<String> failure) {
        worker.submit(() -> {
            try {
                T result = task.call();
                ui(() -> { if (!disposed) success.accept(result); });
            } catch (Exception e) {
                ui(() -> { if (!disposed) failure.accept(error(e)); });
            }
        });
    }

    void connect(Connection next, boolean discardLocal) {
        if (loading) return;
        if (!pending.isEmpty() && !discardLocal) throw new IllegalStateException("Export or send the pending MPS edits before changing branches.");
        loading = true;
        long before = localVersion;
        show("Loading " + next.label() + "…");
        fetch(() -> next.client().snapshot(next.path()), snapshot -> {
            try {
                if (before != localVersion) throw new IllegalStateException("The local model changed while loading. Save or export the new edits first.");
                install(next, snapshot);
                pending.clear();
                blocked = false;
                commit = null;
                show("Connected to " + next.label());
            } catch (RuntimeException e) { show(error(e)); }
            finally { loading = false; emit(); }
        }, e -> { loading = false; show(e); });
    }

    void retry() {
        blocked = false;
        show("Retrying synchronization…");
        worker.submit(this::tick);
    }

    void disconnect() {
        if (loading) throw new IllegalStateException("Wait for the working copy to finish loading.");
        access.executeCommand(this::unbind);
        connection = null;
        state = null;
        commit = null;
        blocked = false;
        localVersion++;
        pending.clear();
        refreshRoots();
        show("Disconnected. Choose a branch to load again.");
    }

    void requestCommit(String text) {
        if (connection == null || loading || blocked) throw new IllegalStateException("Connect or resolve the sync problem before committing.");
        if (text == null || text.isBlank()) return;
        commit = text.strip();
        show("Sending pending edits before commit…");
        worker.submit(this::tick);
    }

    Connection connection() { return connection; }
    Status status() { return new Status(message, state, pending.stream().mapToInt(p -> p.edits.size()).sum(), blocked, connection != null, loading); }

    Recovery recovery() {
        if (connection == null || pending.isEmpty()) throw new IllegalStateException("There are no unsent batches to export.");
        return new Recovery(connection.client().url, connection.repo(), connection.branch(), state,
                pending.stream().map(p -> new RecoveryBatch(p.id, p.request, p.edits)).toList());
    }

    Editor open(String root) {
        if (model == null) return null;
        var file = access.computeReadAction(() -> {
            var node = model.getNode(parseId(root));
            return node == null ? null : NodeVirtualFileSystem.getInstance().getFileFor(node.getModel().getRepository(), node);
        });
        if (file == null) return null;

        // The MPS test environment needs an explicit file editor provider.
        if (ApplicationManager.getApplication().isUnitTestMode()) {
            file.putUserData(FileEditorProvider.KEY, FileEditorProviderManager.getInstance().getProvider("MPSFileEditor"));
        }
        // Opening a file pumps IDE events that must run outside the model read action.
        var editors = FileEditorManager.getInstance(ProjectHelper.toIdeaProject(project)).openFile(file, true, true);
        for (var editor : editors) {
            if (editor instanceof MPSFileNodeEditor nodeEditor) return nodeEditor.getNodeEditor();
        }
        return null;
    }

    private void tick() {
        if (disposed) return;
        Step step = null;
        try {
            step = edt(this::nextStep);
            if (step == null) return;
            if (step.send() != null) send(step);
            else if (step.commit() != null) publish(step);
            else pull(step);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            Step attempted = step;
            ui(() -> {
                if (disposed || attempted == null || connection != attempted.connection()) return;
                if (e instanceof SyncClient.Failure failure && (failure.status == 400 || failure.status == 404 || failure.status == 409)) {
                    if (attempted.commit() != null && failure.status == 409) {
                        // The commit is a separate command. Refresh, leaving any unsent edit batches intact.
                        commit = null;
                    } else blocked = true;
                }
                show(error(e));
            });
        }
    }

    private Step nextStep() {
        if (disposed || loading || blocked || connection == null) return null;
        Pending next = pending.peekFirst();
        if (next != null && !state.busy()) {
            if (next.request == null) next.request = new Batch(next.id, state.epoch(), state.revision(), next.edits, true);
            return new Step(connection, state, next, null);
        }
        String publish = next == null && !state.busy() ? commit : null;
        return new Step(connection, state, null, publish);
    }

    private void send(Step step) throws Exception {
        var result = step.connection().client().edit(step.connection().path(), step.send().request);
        var preceding = changesBefore(step, result);
        edt(() -> {
            if (current(step) && pending.peekFirst() == step.send()) {
                if (!canApplyToPending(preceding, step.send())) {
                    blocked = true;
                    show("The edit was saved. Review remote changes before sending the remaining MPS edits. Export the queue before reloading.");
                    return null;
                }
                applyRemote(preceding);
                pending.removeFirst();
                state = result.state();
                show("Synchronized with " + connection.label());
            }
            return null;
        });
    }

    private List<BatchResult> changesBefore(Step step, BatchResult result) throws Exception {
        // The acknowledged batch is already present in the optimistic local model.
        State checkpoint = step.checkpoint();
        long through = result.state().revision() - (result.changes().isEmpty() ? 0 : 1);
        if (through == checkpoint.revision()) return List.of();
        var feed = step.connection().client().changes(step.connection().path(), checkpoint);
        if (!feed.reload() && checkpoint.epoch().equals(feed.state().epoch()) && through > checkpoint.revision()) {
            var preceding = new ArrayList<BatchResult>();
            long cursor = checkpoint.revision();
            for (BatchResult batch : feed.batches()) {
                if (batch.state().revision() != cursor + 1) break;
                preceding.add(batch);
                if (++cursor == through) return preceding;
            }
        }
        throw new SyncClient.Failure(409, "The edit was saved but the earlier changes are unavailable. Export the queue before reloading.");
    }

    private boolean canApplyToPending(List<BatchResult> batches, Pending acknowledged) {
        if (batches.isEmpty() || pending.isEmpty() || (acknowledged != null && pending.size() == 1)) return true;
        var changed = new HashSet<String>();
        for (BatchResult batch : batches) {
            if (batch.roots() == null) return false;
            changed.addAll(batch.roots());
        }
        return access.computeReadAction(() -> {
            for (Pending local : pending) {
                if (local == acknowledged) continue;
                if (local.request != null) return false;
                for (Edit edit : local.edits) {
                    boolean folder = edit.kind().equals("folder");
                    if (!folder && !edit.kind().equals("property")) return false;
                    var node = model.getNode(parseId(edit.node()));
                    if (node == null || changed.contains(id(node.getContainingRoot()))
                            || !ModelTree.hasDefaultPropertyAccess(node, folder ? PACKAGE : property(edit.feature()))) return false;
                }
            }
            return true;
        });
    }

    private void publish(Step step) throws Exception {
        var before = step.checkpoint();
        var result = step.connection().client().commit(step.connection().path(), new Publish(before.epoch(), before.revision(), before.head(), step.commit()));
        edt(() -> {
            if (current(step)) {
                if (step.commit().equals(commit)) commit = null;
                state = result.state();
                show("Published commit " + shortId(result.commit().id()));
            }
            return null;
        });
    }

    private void pull(Step step) throws Exception {
        var result = step.connection().client().changes(step.connection().path(), step.checkpoint());
        if (result.reload()) {
            var snapshot = step.connection().client().snapshot(step.connection().path());
            edt(() -> {
                if (current(step) && canApply(snapshot.state())) {
                    install(step.connection(), snapshot);
                    show("Reloaded " + connection.label() + " at the server revision.");
                }
                return null;
            });
            return;
        }
        edt(() -> {
            if (!current(step)) return null;
            if (!canApplyToPending(result.batches(), null)) {
                blocked = true;
                show("The server changed while local edits were queued. Export pending edits before reloading the server draft.");
                return null;
            }
            applyRemote(result.batches());
            State before = state;
            state = result.state();
            if (!state.equals(before) || !result.batches().isEmpty()) show("Synchronized with " + connection.label());
            else if (!message.startsWith("Published commit") && !message.startsWith("Synchronized") && !message.startsWith("Connected")) {
                show("Connected to " + connection.label());
            }
            return null;
        });
    }

    private void applyRemote(List<BatchResult> batches) {
        if (batches.isEmpty()) return;
        applying = true;
        try {
            access.executeCommand(() -> {
                for (BatchResult batch : batches) {
                    for (Edit edit : batch.changes()) ModelTree.apply(model, edit);
                }
                model.setChanged(false);
            });
        } catch (RuntimeException e) {
            blocked = true;
            throw e;
        } finally { applying = false; }
        refreshRoots();
    }

    private boolean current(Step step) {
        return !disposed && !loading && connection == step.connection() && state == step.checkpoint();
    }

    private boolean canApply(State incoming) {
        if (pending.isEmpty() || (incoming.epoch().equals(state.epoch()) && incoming.revision() == state.revision())) return true;
        blocked = true;
        show("The server changed while local edits were queued. Export pending edits before reloading the server draft.");
        return false;
    }

    private void install(Connection next, Snapshot snapshot) {
        SModelReference reference = persistence().createModelReference(snapshot.model());
        applying = true;
        try {
            access.executeCommand(() -> {
                List<SModule> languages = new ArrayList<>();
                for (String language : LANGUAGES) {
                    SModule module = project.getProjectModules().stream().filter(item -> item.getModuleName().equals(language)).findFirst().orElseThrow(
                            () -> new IllegalStateException("Open the built Agreement sample project with " + language + " in its modules."));
                    languages.add(module);
                }
                var declarations = persistence().createModelReference(DECLARATIONS);
                if (declarations.resolve(project.getRepository()) == null) throw new IllegalStateException("The Agreement declarations model is unavailable.");
                if (model == null || !model.getReference().equals(reference)) {
                    var registered = project.getRepository().getModule(reference.getModuleReference().getModuleId());
                    if (registered != null && registered != module) throw new IllegalStateException("This repository is already loaded in another MPS project.");
                    unbind();
                    var descriptor = new SolutionDescriptor();
                    descriptor.setId((ModuleId) reference.getModuleReference().getModuleId());
                    descriptor.setNamespace(reference.getModuleReference().getModuleName());
                    for (var language : languages) descriptor.getDependencies().add(new Dependency(language.getModuleReference(), false));
                    module = new Solution(descriptor, null);
                    project.addModule(module);
                    model = new MemoryModel(reference);
                    module.registerModel(model);
                    for (var language : languages) model.addLanguage(MetaAdapterFactory.getLanguage(language.getModuleReference()));
                    model.addModelImport(declarations);
                    capture = new CommandCapture(access, () -> applying, this::queue);
                    model.addChangeListener(capture);
                    access.addCommandListener(capture);
                } else {
                    var existing = new ArrayList<org.jetbrains.mps.openapi.model.SNode>();
                    model.getRootNodes().forEach(existing::add);
                    existing.forEach(model::removeRootNode);
                }
                for (var root : snapshot.roots()) ModelTree.load(model, root);
                model.setChanged(false);
            });
            connection = next;
            state = snapshot.state();
            refreshRoots();
        } finally { applying = false; }
    }

    private void queue(List<Edit> edits) {
        Runnable enqueue = () -> {
            if (disposed || connection == null) return;
            localVersion++;
            pending.addLast(new Pending(edits));
            ui(() -> {
                if (disposed) return;
                refreshRoots();
                if (!blocked && !pending.isEmpty()) show("MPS changes queued for synchronization.");
                else emit();
            });
            worker.submit(this::tick);
        };
        if (SwingUtilities.isEventDispatchThread()) enqueue.run();
        else ui(enqueue);
    }

    private void refreshRoots() {
        if (model == null) { rootsListener.accept(List.of()); return; }
        List<RootSummary> roots = access.computeReadAction(() -> {
            var result = new ArrayList<RootSummary>();
            for (var root : model.getRootNodes()) result.add(ModelTree.summary(root));
            result.sort(Comparator.comparing(RootSummary::folder).thenComparing(RootSummary::label));
            return result;
        });
        rootsListener.accept(roots);
    }

    private void show(String text) { message = text; emit(); }
    private void emit() { statusListener.accept(status()); }

    private void unbind() {
        if (capture != null) {
            model.removeChangeListener(capture);
            access.removeCommandListener(capture);
            capture = null;
        }
        if (module != null) project.removeModule(module);
        model = null;
        module = null;
    }

    @Override public void dispose() {
        disposed = true;
        worker.shutdownNow();
        ui(() -> { if (module != null && !project.isDisposed()) access.runWriteAction(this::unbind); });
    }

    private static String shortId(String id) { return id.substring(0, Math.min(id.length(), 8)); }
    private static String error(Throwable e) { return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(); }
    private static void ui(Runnable action) {
        // Scheduling also keeps listener notification callbacks outside command-finish dispatch.
        ApplicationManager.getApplication().invokeLater(action, ModalityState.nonModal());
    }

    private static <T> T edt(Callable<T> action) throws Exception {
        var task = new FutureTask<>(action);
        ui(task);
        try { return task.get(); }
        catch (ExecutionException e) {
            if (e.getCause() instanceof Exception exception) throw exception;
            throw e;
        }
    }
}
