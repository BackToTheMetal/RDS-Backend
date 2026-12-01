package testbed.plugin;

import org.jetbrains.mps.openapi.event.SNodeAddEvent;
import org.jetbrains.mps.openapi.event.SNodeRemoveEvent;
import org.jetbrains.mps.openapi.event.SPropertyChangeEvent;
import org.jetbrains.mps.openapi.event.SReferenceChangeEvent;
import org.jetbrains.mps.openapi.model.SNodeChangeListener;
import org.jetbrains.mps.openapi.module.ModelAccess;
import org.jetbrains.mps.openapi.repository.CommandListener;
import testbed.shared.ModelTree;

import javax.swing.SwingUtilities;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static testbed.shared.NodeCodec.*;
import static testbed.shared.Wire.Edit;

final class CommandCapture implements SNodeChangeListener, CommandListener {
    private final ModelAccess access;
    private final BooleanSupplier applying;
    private final Consumer<List<Edit>> deliver;
    private final List<Edit> edits = new ArrayList<>();

    CommandCapture(ModelAccess access, BooleanSupplier applying, Consumer<List<Edit>> deliver) {
        this.access = access;
        this.applying = applying;
        this.deliver = deliver;
    }

    @Override public void propertyChanged(SPropertyChangeEvent event) {
        if (applying.getAsBoolean()) return;
        var node = event.getNode();
        if (node.getParent() == null && PACKAGE.equals(event.getProperty())) append(Edit.folder(id(node), ModelTree.folder(node)));
        else append(Edit.property(id(node), feature(event.getProperty()), event.getNewValue()));
    }

    @Override public void referenceChanged(SReferenceChangeEvent event) {
        if (applying.getAsBoolean()) return;
        append(Edit.reference(id(event.getNode()), feature(event.getAssociationLink()), target(event.getNewValue(), event.getModel())));
    }

    @Override public void nodeAdded(SNodeAddEvent event) {
        if (applying.getAsBoolean()) return;
        var child = event.getChild();
        if (event.isRoot()) append(Edit.add(null, null, null, encode(child), ModelTree.folder(child)));
        else {
            var nextSibling = child.getNextSibling();
            append(Edit.add(id(event.getParent()), feature(event.getAggregationLink()), nextSibling == null ? null : id(nextSibling), encode(child), null));
        }
    }

    @Override public void nodeRemoved(SNodeRemoveEvent event) {
        if (!applying.getAsBoolean()) append(Edit.remove(id(event.getChild())));
    }

    private void append(Edit edit) {
        synchronized (edits) { edits.add(edit); }
        if (!access.isCommandAction()) SwingUtilities.invokeLater(this::commandFinished);
    }

    @Override public void commandFinished() {
        List<Edit> completed;
        synchronized (edits) {
            if (edits.isEmpty()) return;
            completed = List.copyOf(edits);
            edits.clear();
        }
        deliver.accept(completed);
    }
}
