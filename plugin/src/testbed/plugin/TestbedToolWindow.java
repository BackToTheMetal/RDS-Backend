package testbed.plugin;

import com.intellij.ide.util.PropertiesComponent;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowFactory;
import com.intellij.ui.content.ContentFactory;
import jetbrains.mps.ide.project.ProjectHelper;

import javax.swing.BorderFactory;
import javax.swing.DefaultComboBoxModel;
import javax.swing.DefaultListCellRenderer;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.FlowLayout;
import java.awt.GridLayout;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Locale;

import static testbed.shared.Wire.*;

public final class TestbedToolWindow implements ToolWindowFactory, DumbAware {
    @Override public void createToolWindowContent(Project project, ToolWindow window) {
        var panel = new Panel(project);
        var content = ContentFactory.getInstance().createContent(panel, "Agreement", false);
        content.setDisposer(panel);
        window.getContentManager().addContent(content);
    }

    private record Choice(String id, String label) {
        @Override public String toString() { return label; }
    }

    private record Catalog(Experiments experiments, List<Repository> repositories) {}

    private static final class Panel extends JPanel implements Disposable {
        private static final String URL_PROPERTY = "testbed.mps.persistence.url";
        private final Project project;
        private final JTextField address;
        private final JComboBox<Choice> experiments = new JComboBox<>();
        private final JComboBox<Choice> repositories = new JComboBox<>();
        private final JComboBox<Choice> branches = new JComboBox<>();
        private final JLabel status = new JLabel("Choose a backend and load a branch.");
        private final JLabel revision = new JLabel(" ");
        private final JTextField filter = new JTextField();
        private final DefaultListModel<RootSummary> rootRows = new DefaultListModel<>();
        private final JList<RootSummary> roots = new JList<>(rootRows);
        private final JButton load = new JButton("Load working copy");
        private final JButton open = new JButton("Open root");
        private final JButton commit = new JButton("Commit");
        private final JButton retry = new JButton("Retry");
        private final JButton export = new JButton("Export pending");
        private final JButton reload = new JButton("Reload server draft");
        private final JButton disconnect = new JButton("Disconnect");
        private final SyncSession session;
        private List<RootSummary> allRoots = List.of();
        private SyncClient client;
        private Experiments catalog;
        private long catalogVersion;
        private boolean populating;

        Panel(Project project) {
            super(new BorderLayout(8, 8));
            this.project = project;
            address = new JTextField(PropertiesComponent.getInstance(project).getValue(URL_PROPERTY, "http://127.0.0.1:8080"));
            session = new SyncSession(ProjectHelper.fromIdeaProjectOrFail(project), this::update, values -> {
                allRoots = values;
                filterRoots();
            });
            setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));
            var controls = new JPanel(new GridLayout(0, 1, 0, 4));
            var connect = new JButton("Browse backend");
            controls.add(labeled("Experiment", experiments));
            experiments.setEnabled(false);
            controls.add(labeled("Backend URL", address));
            controls.add(actions(connect));
            controls.add(labeled("Repository", repositories));
            controls.add(labeled("Branch", branches));
            controls.add(actions(load));
            controls.add(status);
            controls.add(revision);
            controls.add(labeled("Filter roots", filter));
            add(controls, BorderLayout.NORTH);
            add(new JScrollPane(roots), BorderLayout.CENTER);
            var commands = new JPanel(new GridLayout(0, 1));
            commands.add(actions(open, commit, disconnect));
            commands.add(actions(retry, reload, export));
            add(commands, BorderLayout.SOUTH);

            roots.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
            roots.setCellRenderer(new DefaultListCellRenderer() {
                @Override public Component getListCellRendererComponent(JList<?> list, Object value, int index, boolean selected, boolean focus) {
                    var item = (RootSummary) value;
                    return super.getListCellRendererComponent(list, (item.folder().isEmpty() ? "" : item.folder() + " / ") + item.label(), index, selected, focus);
                }
            });
            roots.addListSelectionListener(ignored -> open.setEnabled(roots.getSelectedValue() != null));
            roots.addMouseListener(new MouseAdapter() {
                @Override public void mouseClicked(MouseEvent e) { if (e.getClickCount() == 2) openRoot(); }
            });
            connect.addActionListener(ignored -> browse());
            address.addActionListener(ignored -> browse());
            experiments.addActionListener(ignored -> selectExperiment());
            repositories.addActionListener(ignored -> { if (!populating) loadBranches(); });
            branches.addActionListener(ignored -> update(session.status()));
            load.addActionListener(ignored -> loadSelection());
            open.addActionListener(ignored -> openRoot());
            commit.addActionListener(ignored -> {
                String message = Messages.showInputDialog(project, "Commit message", "Commit Shared Draft", null);
                safely(() -> session.requestCommit(message));
            });
            retry.addActionListener(ignored -> session.retry());
            disconnect.addActionListener(ignored -> {
                if (session.status().queued() > 0 && Messages.showYesNoDialog(project,
                        "Disconnecting will discard unsent local edits. Export them first if you need a recovery copy.", "Disconnect", null) != Messages.YES) return;
                safely(session::disconnect);
            });
            export.addActionListener(ignored -> safely(this::export));
            reload.addActionListener(ignored -> {
                var connection = session.connection();
                if (connection == null) return;
                if (session.status().queued() > 0 && Messages.showYesNoDialog(project,
                        "Reloading will discard the unsent local edits. Export them first if you need a recovery copy.", "Reload Server Draft", null) != Messages.YES) return;
                safely(() -> session.connect(connection, true));
            });
            filter.getDocument().addDocumentListener(new DocumentListener() {
                @Override public void insertUpdate(DocumentEvent e) { filterRoots(); }
                @Override public void removeUpdate(DocumentEvent e) { filterRoots(); }
                @Override public void changedUpdate(DocumentEvent e) { filterRoots(); }
            });
            update(session.status());
            browse();
        }

        private void selectExperiment() {
            if (populating || catalog == null) return;
            var choice = (Choice) experiments.getSelectedItem();
            if (choice == null || (client != null && catalog.current().id().equals(choice.id()))) return;
            catalog.items().stream().filter(item -> item.id().equals(choice.id())).findFirst().ifPresent(item -> {
                address.setText(item.editorUrl());
                browse();
            });
        }

        private void browse() {
            safely(() -> {
                SyncClient candidate = new SyncClient(address.getText());
                status("Listing repositories…");
                long version = ++catalogVersion;
                client = null;
                populating = true;
                repositories.setModel(new DefaultComboBoxModel<>());
                branches.setModel(new DefaultComboBoxModel<>());
                populating = false;
                load.setEnabled(false);
                session.fetch(() -> new Catalog(candidate.experiments(), candidate.repositories()), available -> {
                    if (version != catalogVersion) return;
                    client = candidate;
                    catalog = available.experiments();
                    PropertiesComponent.getInstance(project).setValue(URL_PROPERTY, candidate.url);
                    populating = true;
                    var profiles = catalog == null ? List.<Experiment>of() : catalog.items();
                    experiments.setModel(new DefaultComboBoxModel<>(profiles.stream()
                            .map(item -> new Choice(item.id(), item.name())).toArray(Choice[]::new)));
                    if (catalog != null) experiments.setSelectedItem(new Choice(catalog.current().id(), catalog.current().name()));
                    experiments.setEnabled(profiles.size() > 1);
                    repositories.setModel(new DefaultComboBoxModel<>(available.repositories().stream()
                            .map(repo -> new Choice(repo.id(), repo.name())).toArray(Choice[]::new)));
                    populating = false;
                    loadBranches();
                    if (available.repositories().isEmpty()) status("Set up the default project in the web editor, then browse again.");
                }, error -> {
                    if (version == catalogVersion) status(error);
                });
            });
        }

        private void loadBranches() {
            Choice repository = (Choice) repositories.getSelectedItem();
            branches.setModel(new DefaultComboBoxModel<>());
            update(session.status());
            if (repository == null || client == null) return;
            SyncClient endpoint = client;
            long version = ++catalogVersion;
            status("Listing branches…");
            session.fetch(() -> endpoint.branches(repository.id()), result -> {
                if (version != catalogVersion) return;
                branches.setModel(new DefaultComboBoxModel<>(result.stream().map(branch -> new Choice(branch.id(), branch.name())).toArray(Choice[]::new)));
                result.stream().filter(branch -> branch.name().equals("main")).findFirst()
                        .ifPresent(branch -> branches.setSelectedItem(new Choice(branch.id(), branch.name())));
                update(session.status());
                status(result.isEmpty() ? "The repository has no branches." : "Select a branch to load.");
            }, error -> {
                if (version == catalogVersion) status(error);
            });
        }

        private void loadSelection() {
            Choice repo = (Choice) repositories.getSelectedItem();
            Choice branch = (Choice) branches.getSelectedItem();
            if (client == null || repo == null || branch == null) return;
            String label = (catalog == null ? "" : catalog.current().name() + " / ") + repo.label() + " / " + branch.label();
            var next = new SyncSession.Connection(client, repo.id(), branch.id(), label);
            var existing = session.connection();
            var state = session.status();
            if (state.queued() > 0) { status("Send or export the unsent local edits before switching working copies."); return; }
            if (existing != null && (!existing.path().equals(next.path()) || !existing.client().url.equals(client.url))
                    && state.server() != null && state.server().pendingEdits() > 0 && Messages.showYesNoDialog(project,
                    "Keep the current shared draft and load the selected working copy?", "Switch With Pending Edits", null) != Messages.YES) return;
            safely(() -> session.connect(next, false));
        }

        private void filterRoots() {
            RootSummary selected = roots.getSelectedValue();
            String text = filter.getText().toLowerCase(Locale.ROOT);
            rootRows.clear();
            allRoots.stream().filter(root -> (root.label() + " " + root.folder()).toLowerCase(Locale.ROOT).contains(text)).forEach(rootRows::addElement);
            if (selected != null) {
                for (int i = 0; i < rootRows.size(); i++) {
                    if (rootRows.get(i).id().equals(selected.id())) { roots.setSelectedIndex(i); break; }
                }
            }
            open.setEnabled(roots.getSelectedValue() != null);
        }

        private void openRoot() {
            RootSummary root = roots.getSelectedValue();
            if (root != null) safely(() -> session.open(root.id()));
        }

        private void export() throws java.io.IOException {
            SyncSession.Recovery recovery = session.recovery();
            var picker = new JFileChooser();
            picker.setSelectedFile(new java.io.File("mps-pending-edits.json"));
            if (picker.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
            var path = picker.getSelectedFile().toPath();
            if (Files.exists(path) && Messages.showYesNoDialog(project, "Replace the selected file?", "Export Pending Edits", null) != Messages.YES) return;
            Files.writeString(path, JSON.toJson(recovery), StandardCharsets.UTF_8);
            status("Exported " + recovery.batches().size() + " pending batches.");
        }

        private void update(SyncSession.Status info) {
            status(info.message());
            State state = info.server();
            revision.setText(state == null ? " " : "r" + state.revision() + " · " + state.pendingEdits() + " shared edits · " + info.queued() + " local queued");
            revision.setToolTipText(state == null ? null : "Committed head " + state.head());
            load.setEnabled(client != null && !info.loading() && branches.getSelectedItem() != null);
            commit.setEnabled(info.connected() && !info.loading() && !info.blocked() && !state.busy() && (state.pendingEdits() > 0 || info.queued() > 0));
            retry.setEnabled(info.connected() && !info.loading());
            reload.setEnabled(info.connected() && !info.loading());
            disconnect.setEnabled(info.connected() && !info.loading());
            export.setEnabled(info.queued() > 0 && !info.loading());
        }

        private void status(String text) { status.setText(text); status.setToolTipText(text); }
        private void safely(Action action) {
            try { action.run(); }
            catch (Exception e) { status(e.getMessage() == null ? e.toString() : e.getMessage()); }
        }

        private static JPanel labeled(String text, Component field) {
            var panel = new JPanel(new BorderLayout(5, 2));
            var label = new JLabel(text);
            label.setLabelFor(field);
            panel.add(label, BorderLayout.WEST);
            panel.add(field, BorderLayout.CENTER);
            return panel;
        }

        private static JPanel actions(JButton... buttons) {
            var panel = new JPanel(new FlowLayout(FlowLayout.LEADING, 4, 2));
            for (var button : buttons) panel.add(button);
            return panel;
        }

        @Override public void dispose() { session.dispose(); }
        private interface Action { void run() throws Exception; }
    }
}
