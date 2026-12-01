package testbed.server;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static testbed.shared.Wire.*;

/** Immutable inputs for preparing property and folder changes outside MPS model access. */
record RootEditPlan(Map<String, Root> roots, List<Operation> operations) {
    record Operation(String root, List<String> path, Edit edit) {}
    record Prepared(Map<String, Root> originals, Map<String, Root> changed, List<Edit> edits) {}

    Prepared prepare() {
        var updated = new LinkedHashMap<>(roots);
        var applied = new ArrayList<Edit>();
        for (Operation operation : operations) {
            Root before = updated.get(operation.root());
            Edit edit = operation.edit();
            Root after = before;
            if (edit.kind().equals("folder")) {
                if (!before.folder().equals(edit.folder())) after = new Root(edit.folder(), before.tree());
            } else {
                Node tree = updateProperty(before.tree(), operation.path(), 0, edit);
                if (tree != before.tree()) after = new Root(before.folder(), tree);
            }
            if (after != before) {
                updated.put(operation.root(), after);
                applied.add(edit);
            }
        }
        updated.entrySet().removeIf(entry -> entry.getValue().equals(roots.get(entry.getKey())));
        return new Prepared(roots, Map.copyOf(updated), List.copyOf(applied));
    }

    private static Node updateProperty(Node node, List<String> path, int offset, Edit edit) {
        if (offset == path.size()) {
            var properties = new ArrayList<>(node.properties());
            Property previous = properties.stream().filter(p -> p.feature().id().equals(edit.feature().id())).findFirst().orElse(null);
            if (Objects.equals(previous == null ? null : previous.value(), edit.value())) return node;
            if (previous != null) properties.remove(previous);
            if (edit.value() != null) properties.add(new Property(edit.feature(), edit.value()));
            properties.sort(Comparator.comparing(p -> p.feature().id()));
            return new Node(node.id(), node.concept(), properties, node.references(), node.children());
        }
        for (int i = 0; i < node.children().size(); i++) {
            Child child = node.children().get(i);
            if (!child.node().id().equals(path.get(offset))) continue;
            Node updated = updateProperty(child.node(), path, offset + 1, edit);
            if (updated == child.node()) return node;
            var children = new ArrayList<>(node.children());
            children.set(i, new Child(child.role(), updated));
            return new Node(node.id(), node.concept(), node.properties(), node.references(), children);
        }
        throw new IllegalStateException("The captured node path is absent from its root.");
    }
}
