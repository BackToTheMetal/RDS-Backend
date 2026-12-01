package testbed.shared;

import jetbrains.mps.smodel.language.ConceptRegistry;
import jetbrains.mps.smodel.runtime.base.BasePropertyConstraintsDescriptor;
import org.jetbrains.mps.openapi.language.SProperty;
import org.jetbrains.mps.openapi.model.SNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static testbed.shared.NodeCodec.*;
import static testbed.shared.Wire.*;

public final class ModelTree {
    private ModelTree() {}

    public static SNode require(MemoryModel model, String id) {
        SNode node = model.getNode(parseId(id));
        if (node == null) throw new IllegalArgumentException("Node " + id + " was not found in the draft.");
        return node;
    }

    public static Root capture(SNode root) {
        return new Root(folder(root), encode(root));
    }

    public static String folder(SNode root) {
        String virtualPackage = root.getProperty(PACKAGE);
        return virtualPackage == null ? "" : virtualPackage.replace('.', '/');
    }

    public static void setFolder(SNode root, String folder) {
        root.setProperty(PACKAGE, folder == null || folder.isEmpty() ? null : folder.replace('/', '.'));
    }

    /** Property access with no language code that could depend on other parts of the model. */
    public static boolean hasDefaultPropertyAccess(SNode node, SProperty property) {
        var descriptor = ConceptRegistry.getInstance().getConstraintsDescriptor(node.getConcept()).getProperty(property);
        return descriptor instanceof BasePropertyConstraintsDescriptor standard
                && standard.isGetterDefault() && standard.isSetterDefault() && standard.isValidatorDefault();
    }

    public static RootSummary summary(SNode root) {
        return new RootSummary(id(root), folder(root), label(root), root.getConcept().getName());
    }

    public static void load(MemoryModel model, Root root) {
        SNode node = instantiate(model, root.tree());
        setFolder(node, root.folder());
        model.addRootNode(node);
    }

    public static List<Root> snapshot(MemoryModel model) {
        List<Root> roots = new ArrayList<>();
        for (SNode root : model.getRootNodes()) roots.add(capture(root));
        return roots;
    }

    /** Apply one normalized edit. Validation and transaction boundaries belong to the caller. */
    public static boolean apply(MemoryModel model, Edit edit) {
        if (edit.kind().equals("add")) {
            if (edit.parent() == null) load(model, new Root(edit.folder(), edit.tree()));
            else insert(model, edit, instantiate(model, edit.tree()));
            return true;
        }
        SNode node = require(model, edit.node());
        switch (edit.kind()) {
            case "remove" -> remove(model, node);
            case "move" -> {
                String oldFolder = node.getParent() == null ? folder(node) : "";
                remove(model, node);
                if (edit.parent() == null) {
                    setFolder(node, edit.folder() == null ? oldFolder : edit.folder());
                    model.addRootNode(node);
                } else {
                    if (!oldFolder.isEmpty()) node.setProperty(PACKAGE, null);
                    insert(model, edit, node);
                }
            }
            case "property" -> {
                var property = property(edit.feature());
                if (Objects.equals(node.getProperty(property), edit.value())) return false;
                node.setProperty(property, edit.value());
            }
            case "reference" -> {
                var link = reference(edit.feature());
                if (Objects.equals(target(node.getReference(link), model), edit.target())) return false;
                setTarget(node, link, edit.target());
            }
            case "folder" -> {
                if (folder(node).equals(edit.folder())) return false;
                setFolder(node, edit.folder());
            }
            default -> throw new IllegalArgumentException("Unknown edit " + edit.kind());
        }
        return true;
    }

    public static void remove(MemoryModel model, SNode node) {
        if (node.getParent() == null) model.removeRootNode(node);
        else node.getParent().removeChild(node);
    }

    private static void insert(MemoryModel model, Edit edit, SNode node) {
        SNode parent = require(model, edit.parent());
        SNode before = edit.before() == null ? null : require(model, edit.before());
        if (before != null && before.getParent() != parent) throw new IllegalArgumentException("Insertion anchor belongs to another parent.");
        parent.insertChildBefore(role(edit.feature()), node, before);
    }
}
