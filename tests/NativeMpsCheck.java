package testbed.plugin;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import jetbrains.mps.openapi.editor.cells.EditorCell;
import jetbrains.mps.openapi.editor.cells.EditorCell_Collection;
import jetbrains.mps.openapi.editor.cells.EditorCell_Label;
import jetbrains.mps.smodel.constraints.ModelConstraints;
import jetbrains.mps.tool.environment.EnvironmentConfig;
import jetbrains.mps.tool.environment.IdeaEnvironment;
import org.jetbrains.mps.openapi.model.SNode;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static testbed.shared.NodeCodec.*;
import static testbed.shared.Wire.*;

/** Uses the pinned IDE test environment to run the production plugin session and native editor. */
public final class NativeMpsCheck {
    public static void main(String[] args) {
        try {
            run(new File(args[0]), args[1], System.getProperty("testbed.native.mode"));
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }

    private static void run(File agreement, String url, String mode) throws Exception {
        boolean reload = "reload".equals(mode);
        boolean watchBrowser = "watch-browser".equals(mode);
        var config = EnvironmentConfig.emptyConfig().withDefaultPlugins().withBootstrapLibraries().withWorkbenchPath()
                .withJavaPlugin().withTestModeOn();
        var environment = new IdeaEnvironment(config);
        environment.init();
        var project = environment.openProject(agreement);
        var access = project.getModelAccess();
        var client = new SyncClient(url);
        var repository = client.repositories().getFirst();
        var branch = client.branches(repository.id()).stream().filter(item -> item.name().equals("main")).findFirst().orElseThrow();
        var connection = new SyncSession.Connection(client, repository.id(), branch.id(), "Native verification / main");
        var session = edt(() -> new SyncSession(project, ignored -> {}, ignored -> {}));
        try {
            Snapshot original = client.snapshot(connection.path());
            Node rootData = original.roots().stream().filter(root -> root.folder().equals("Residential/Standard")).findFirst().orElseThrow().tree();
            String originalName = property(rootData, "name");
            edt(() -> { session.connect(connection, false); return null; });
            waitFor(session, status -> status.connected() && !status.loading());
            var editor = edt(() -> session.open(rootData.id()));
            require(editor != null && !editor.getCurrentEditorComponent().isReadOnly(), "The native editor did not open in edit mode.");
            SNode root = edt(() -> access.computeReadAction(() -> editor.getCurrentEditorComponent().getEditedNode()));
            require(edt(() -> access.computeReadAction(() -> encode(root).equals(rootData))), "The native model did not preserve the complete root tree.");
            require(edt(() -> access.computeReadAction(() -> labels(editor.getCurrentEditorComponent().getRootCell()).contains(originalName))),
                    "The native Agreement editor did not render its Plan name.");
            Node eventData = rootData.children().stream().filter(child -> child.role().name().equals("event")).findFirst().orElseThrow().node();
            SNode event = edt(() -> access.computeReadAction(() -> root.getModel().getNode(parseId(eventData.id()))));
            var type = edt(() -> access.computeReadAction(() -> event.getConcept().getReferenceLinks().stream().filter(link -> link.getName().equals("type")).findFirst().orElseThrow()));
            require(edt(() -> access.computeReadAction(() -> label(event.getReferenceTarget(type)).equals(reload || watchBrowser ? "TAX" : "USAGE"))),
                    "The native Agreement declaration reference did not resolve.");
            if (reload) {
                require(original.state().pendingEdits() == 0, "The reloaded branch unexpectedly has drafts.");
                System.out.println("Native MPS reopened the committed Plan and resolved its retargeted declaration after backend restart.");
                return;
            }
            if (watchBrowser) {
                String expectedName = "Browser live verification " + (original.state().revision() + 1);
                System.out.println("Open MPS editor is waiting for the browser to rename this Plan to: " + expectedName);
                long revision = original.state().revision() + 1;
                for (int i = 0; i < 360; i++) {
                    var status = edt(session::status);
                    if (status.blocked()) throw new AssertionError(status.message());
                    if (status.server().revision() == revision && edt(() -> access.computeReadAction(() ->
                            label(root).equals(expectedName) && labels(editor.getCurrentEditorComponent().getRootCell()).contains(expectedName)))) {
                        Thread.sleep(1000);
                        require(client.snapshot(connection.path()).state().revision() == revision, "The browser change was echoed back to the server.");
                        System.out.println("The browser rename appeared in the already open native Plan editor and applied once.");
                        return;
                    }
                    Thread.sleep(250);
                }
                throw new AssertionError("The browser rename did not appear in the open editor in time.");
            }
            System.out.println("Opened Regular in the editable native Agreement editor with resolved references.");

            // Hold the sync worker until a remote edit and an optimistic edit have the same base.
            String other = original.roots().stream().map(Root::tree).filter(node -> !node.id().equals(rootData.id()))
                    .filter(node -> node.properties().stream().anyMatch(p -> p.feature().equals(feature(NAME))))
                    .findFirst().orElseThrow().id();
            var paused = new CountDownLatch(1);
            var resume = new CountDownLatch(1);
            edt(() -> {
                session.fetch(() -> {
                    paused.countDown();
                    if (!resume.await(20, TimeUnit.SECONDS)) throw new IllegalStateException("The test did not release the sync worker.");
                    return null;
                }, ignored -> {}, ignored -> {});
                return null;
            });
            BatchResult remote;
            try {
                require(paused.await(10, TimeUnit.SECONDS), "Could not pause the sync worker.");
                remote = client.edit(connection.path(), new Batch(UUID.randomUUID().toString(), original.state().epoch(), original.state().revision(),
                        List.of(Edit.property(other, feature(NAME), "Earlier remote edit")), true));
                edt(() -> {
                    access.executeCommand(() -> root.setProperty(NAME, "MPS first queued edit"));
                    access.executeCommand(() -> root.setProperty(NAME, "MPS native verified"));
                    return null;
                });
            } finally { resume.countDown(); }
            long revision = original.state().revision() + 3;
            synced(session, revision);
            require(property(lookup(client.snapshot(connection.path()), rootData.id()), "name").equals("MPS native verified"), "Native rename did not reach the REST draft.");
            require(edt(() -> access.computeReadAction(() -> label(root.getModel().getNode(parseId(other))).equals("Earlier remote edit"))),
                    "The native client skipped a remote edit before its acknowledgment.");
            var both = client.changes(connection.path(), original.state()).batches();
            require(both.size() == 3 && both.getFirst().equals(remote), "The edit feed did not retain the earlier remote edit first.");
            var rename = both.get(1);
            var retry = client.edit(connection.path(), new Batch(rename.id(), original.state().epoch(), original.state().revision(), rename.changes(), true));
            require(retry.equals(rename) && client.snapshot(connection.path()).state().revision() == revision,
                    "Retrying the accepted native command added a duplicate change.");
            edt(() -> {
                access.executeCommand(() -> {
                    var scope = ModelConstraints.getReferenceDescriptor(event, type).getScope();
                    for (SNode choice : scope.getAvailableElements("")) {
                        if (label(choice).equals("TAX")) { event.setReferenceTarget(type, choice); return; }
                    }
                    throw new AssertionError("The native editor scope did not contain TAX.");
                });
                return null;
            });
            synced(session, ++revision);
            require(reference(child(lookup(client.snapshot(connection.path()), rootData.id()), "event"), "type").hint().equals("TAX"), "Native retarget did not reach the REST draft.");

            String added = edt(() -> access.executeCommandInEDT(() -> {
                var existing = child(rootData, "value");
                SNode anchor = root.getModel().getNode(parseId(existing.id()));
                SNode value = root.getModel().createNode(anchor.getConcept());
                value.setProperty(NAME, "Added in MPS");
                root.insertChildBefore(anchor.getContainmentLink(), value, anchor);
                return id(value);
            })).get(10, TimeUnit.SECONDS);
            synced(session, ++revision);
            var addition = child(lookup(client.snapshot(connection.path()), rootData.id()), "value");
            require(addition.id().equals(added) && property(addition, "name").equals("Added in MPS"), "A populated child or its order was lost in synchronization.");
            edt(() -> {
                access.executeCommand(() -> root.removeChild(root.getModel().getNode(parseId(added))));
                return null;
            });
            synced(session, ++revision);
            require(lookup(client.snapshot(connection.path()), rootData.id()).children().stream().noneMatch(child -> child.node().id().equals(added)), "Native child deletion did not reach the draft.");

            var events = rootData.children().stream().filter(child -> child.role().name().equals("event")).toList();
            if (events.size() >= 3) {
                String second = events.get(1).node().id();
                String third = events.get(2).node().id();
                edt(() -> {
                    access.executeCommand(() -> {
                        var moved = root.getModel().getNode(parseId(third));
                        var anchor = root.getModel().getNode(parseId(second));
                        var role = moved.getContainmentLink();
                        root.removeChild(moved);
                        root.insertChildBefore(role, moved, anchor);
                    });
                    return null;
                });
                synced(session, ++revision);
                require(lookup(client.snapshot(connection.path()), rootData.id()).children().stream()
                        .filter(child -> child.role().name().equals("event")).toList().get(1).node().id().equals(third),
                        "Native reordering changed the node identity or lost its position.");
            }

            var state = client.snapshot(connection.path()).state();
            var browser = client.edit(connection.path(), new Batch(UUID.randomUUID().toString(), state.epoch(), state.revision(),
                    List.of(Edit.property(rootData.id(), feature(NAME), "Browser verified"))));
            synced(session, browser.state().revision());
            require(edt(() -> access.computeReadAction(() -> label(root).equals("Browser verified"))), "The REST rename did not reach the open native model.");
            Thread.sleep(1000);
            require(client.snapshot(connection.path()).state().revision() == browser.state().revision(), "The native editor echoed the remote rename.");
            System.out.println("Native rename, missed remote edit, reference change, populated child insertion, deletion and reordering synchronized. Accepted batch retry and incoming edit each applied once.");
            edt(() -> { session.requestCommit("Native MPS verification"); return null; });
            synced(session, browser.state().revision() + 1);
            var published = client.snapshot(connection.path()).state();
            require(published.pendingEdits() == 0 && !published.head().equals(state.head()), "The plugin did not publish the draft.");
            System.out.println("Published from the MPS plugin: " + published.head());
        } finally {
            edt(() -> { if (session.connection() != null) session.disconnect(); session.dispose(); return null; });
            environment.closeProject(project);
            environment.dispose();
        }
    }

    private static List<String> labels(EditorCell cell) {
        if (cell instanceof EditorCell_Label text) return List.of(text.getText());
        var result = new ArrayList<String>();
        if (cell instanceof EditorCell_Collection collection) for (var child : collection) result.addAll(labels(child));
        return result;
    }
    private static Node lookup(Snapshot snapshot, String id) { return snapshot.roots().stream().map(Root::tree).filter(root -> root.id().equals(id)).findFirst().orElseThrow(); }
    private static String property(Node node, String name) { return node.properties().stream().filter(property -> property.feature().name().equals(name)).findFirst().orElseThrow().value(); }
    private static Target reference(Node node, String name) { return node.references().stream().filter(reference -> reference.feature().name().equals(name)).findFirst().orElseThrow().target(); }
    private static Node child(Node node, String role) { return node.children().stream().filter(child -> child.role().name().equals(role)).findFirst().orElseThrow().node(); }
    private static void synced(SyncSession session, long revision) throws Exception {
        waitFor(session, status -> status.server() != null && status.server().revision() >= revision && status.queued() == 0);
    }
    private static void waitFor(SyncSession session, Predicate<SyncSession.Status> predicate) throws Exception {
        for (int i = 0; i < 100; i++) {
            var status = edt(session::status);
            if (predicate.test(status)) return;
            if (status.blocked()) throw new AssertionError(status.message());
            Thread.sleep(150);
        }
        throw new AssertionError("Timed out waiting for synchronization: " + edt(session::status));
    }
    private static <T> T edt(Callable<T> action) throws Exception {
        var future = new FutureTask<>(action);
        ApplicationManager.getApplication().invokeLater(future, ModalityState.nonModal());
        return future.get(15, TimeUnit.SECONDS);
    }
    private static void require(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
