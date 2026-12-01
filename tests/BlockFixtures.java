package testbed.server;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

import static testbed.shared.Wire.*;

final class BlockFixtures {
    private static final Feature CONCEPT = new Feature("test.Plan", "Plan");
    private static final Feature NAME = new Feature("test.name", "name");
    private static final Feature TEXT = new Feature("test.text", "text");
    private static final Feature CHILDREN = new Feature("test.children", "children");
    private static final Feature LINK = new Feature("test.link", "link");

    static Commit publish(Store store, String repo, String branch, String head, String message, Node node) {
        return store.publish(repo, branch, head, message, 1, List.of(put(node)));
    }

    static Node tree(Store store, String repo, String head, String root) {
        return store.root(repo, head, root).tree();
    }

    static Node wide() {
        var children = new ArrayList<Child>();
        for (int index = 1; index <= 100; index++) children.add(child(node("wide-%03d".formatted(index), 850, List.of())));
        return new Node("wide", CONCEPT, List.of(new Property(NAME, "Wide root")), List.of(new Association(LINK, new Target(null, "wide-100", null))), children);
    }

    static Node large() {
        var sections = new ArrayList<Child>();
        for (int index = 1; index <= 3; index++) {
            var folders = new ArrayList<Child>();
            for (int folder = 1; folder <= 3; folder++) {
                String id = "section-" + index + "-folder-" + folder;
                var leaves = new ArrayList<Child>();
                for (int leaf = 1; leaf <= 10; leaf++) leaves.add(child(node(id + "-leaf-" + leaf, 1200, List.of())));
                folders.add(child(node(id, 100, leaves)));
            }
            sections.add(child(node("section-" + index, 100, folders)));
        }
        return node("large", 0, sections);
    }

    static Node deep(int level) {
        return node("deep-" + level, 950, level == 40 ? List.of() : List.of(child(deep(level + 1))));
    }

    static Node movedSubtree() {
        Node large = large();
        var first = large.children().getFirst().node();
        var second = large.children().get(1).node();
        var moving = first.children().getFirst();
        large = update(large, first.id(), node -> children(node, node.children().subList(1, node.children().size())));
        var destination = new ArrayList<>(second.children());
        destination.add(1, moving);
        return update(large, second.id(), node -> children(node, destination));
    }

    static Node node(String id, int padding, List<Child> children) {
        return new Node(id, CONCEPT, List.of(new Property(NAME, id), new Property(TEXT, "é".repeat(padding / 2))), List.of(), children);
    }

    static Child child(Node node) { return new Child(CHILDREN, node); }

    static Node children(Node node, List<Child> children) {
        return new Node(node.id(), node.concept(), node.properties(), node.references(), children);
    }

    static Node rename(Node node, String value) {
        return property(node, NAME, value);
    }

    static Node resizeText(Node node, int bytes) {
        return property(node, TEXT, "é".repeat(bytes / 2));
    }

    private static Node property(Node node, Feature feature, String value) {
        var properties = node.properties().stream().map(item -> item.feature().equals(feature) ? new Property(feature, value) : item).toList();
        return new Node(node.id(), node.concept(), properties, node.references(), node.children());
    }

    static void checkOversizedChild(int target) {
        var large = node("large-child", 256 * 1024, List.of());
        var root = node("parent", 0, List.of(child(node("before", 100, List.of())), child(large), child(node("after", 100, List.of()))));
        var planner = new BlockLayout(target);
        var layout = planner.plan(root, BlockLayout.Layout.empty());
        require(layout.blocks().size() == 3 && layout.values().isEmpty(), "The oversized child needs a block of its own.");
        requireInlineBlock(layout.blocks().get(large.id()), large, target);
        require(layout.blocks().entrySet().stream().filter(block -> !block.getKey().equals(large.id()))
                        .allMatch(block -> BlockLayout.bytes(block.getValue().json()) <= target),
                "The surrounding blocks should fit the packing target.");
        require(BlockLayout.reconstruct(root.id(), layout).equals(root), "Isolating the large child changed sibling order.");
    }

    static void requireInlineBlock(BlockLayout.Block block, Node node, int target) {
        require(block != null && block.nodes().keySet().equals(Set.of(node.id()))
                        && node.properties().equals(block.nodes().get(node.id()).properties())
                        && BlockLayout.bytes(block.json()) > target,
                "The oversized record and its complete properties should occupy one inline block.");
    }

    static String legacyBlock(Node node) {
        var record = new BlockLayout.NodeRecord(node.concept(), null, node.references(), null, null, 0);
        return new BlockLayout.Block(Map.of(node.id(), record)).json();
    }

    static Node update(Node node, String id, UnaryOperator<Node> edit) {
        if (node.id().equals(id)) return edit.apply(node);
        return children(node, node.children().stream().map(child -> new Child(child.role(), update(child.node(), id, edit))).toList());
    }

    static Store.Change put(Node node) {
        return Store.Change.put(new RootSummary(node.id(), "fixtures", node.id(), node.concept().name()), node);
    }

    static void expectConflict(Runnable operation) {
        try { operation.run(); }
        catch (Problem problem) {
            require(problem.status == 409, "A rejected change should report a conflict.");
            return;
        }
        throw new AssertionError("Expected a conflict.");
    }

    static void requireMissingRoot(Store store, String repo, String head, String root) {
        try { store.root(repo, head, root); }
        catch (Problem problem) {
            require(problem.status == 404, "A missing root should return 404.");
            return;
        }
        throw new AssertionError("Deleted root remained readable at " + head + ".");
    }

    static void require(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }
}
