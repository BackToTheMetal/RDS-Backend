package testbed.server;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static testbed.shared.Wire.*;

final class MergeDiff {
    private record Location(Node node, String parent, Feature role, int depth) {}
    private record Key(String kind, String id) {}
    private record Value(String name, Object value) {}

    private MergeDiff() {}

    static List<MergeNode> nodes(String root, Root before, Root after, Root target, boolean threeWay) {
        var left = index(before);
        var right = index(after);
        var current = index(target);
        var ids = new LinkedHashSet<>(right.keySet());
        ids.addAll(left.keySet());
        ids.addAll(current.keySet());
        var changes = new ArrayList<MergeNode>();
        for (String id : ids) {
            Location first = left.get(id), last = right.get(id), ours = current.get(id);
            boolean isRoot = id.equals(root);
            var fields = fields(values(first, isRoot ? before : null), values(last, isRoot ? after : null),
                    values(ours, isRoot ? target : null), threeWay);
            boolean incoming = fields.stream().anyMatch(field -> !Objects.equals(field.before(), field.after()));
            incoming |= compareOrder(first, last, ours, threeWay, fields);
            if (fields.isEmpty()) continue;
            var visible = last != null ? last : first != null ? first : ours;
            String kind = !incoming ? "target-only" : first == null ? "added" : last == null ? "deleted" : "modified";
            changes.add(new MergeNode(id, label(visible.node()), visible.node().concept().name(), visible.depth(), kind, fields));
        }
        return changes;
    }

    private static Map<String, Location> index(Root root) {
        var result = new LinkedHashMap<String, Location>();
        if (root != null) index(root.tree(), null, null, 0, result);
        return result;
    }

    private static void index(Node node, String parent, Feature role, int depth, Map<String, Location> index) {
        index.put(node.id(), new Location(node, parent, role, depth));
        for (Child child : node.children()) index(child.node(), node.id(), child.role(), depth + 1, index);
    }

    private static String label(Node node) {
        return node.properties().stream().filter(p -> "name".equals(p.feature().name()) && p.value() != null && !p.value().isBlank())
                .map(Property::value).findFirst().orElseGet(() -> {
                    String concept = node.concept().name();
                    return concept.substring(concept.lastIndexOf('.') + 1);
                });
    }

    private static Map<Key, Value> values(Location location, Root root) {
        if (location == null) return Map.of();
        var result = new LinkedHashMap<Key, Value>();
        result.put(new Key("Node", "presence"), new Value("Presence", "Present"));
        result.put(new Key("Node", "concept"), new Value("Concept", location.node().concept()));
        if (root != null) result.put(new Key("Root", "folder"), new Value("Folder", root.folder()));
        if (location.parent() != null) {
            result.put(new Key("Containment", "parent"), new Value("Parent", location.parent()));
            result.put(new Key("Containment", "role"), new Value("Role", location.role()));
        }
        for (var property : location.node().properties()) {
            result.put(new Key("Property", property.feature().id()), new Value(property.feature().name(), property.value()));
        }
        for (var reference : location.node().references()) {
            result.put(new Key("Reference", reference.feature().id()), new Value(reference.feature().name(), reference.target()));
        }
        return result;
    }

    private static List<MergeField> fields(Map<Key, Value> before, Map<Key, Value> after, Map<Key, Value> target, boolean threeWay) {
        var keys = new LinkedHashSet<>(after.keySet());
        keys.addAll(before.keySet());
        keys.addAll(target.keySet());
        var fields = new ArrayList<MergeField>();
        for (Key key : keys) {
            var first = before.get(key);
            var last = after.get(key);
            var ours = target.get(key);
            Object left = first == null ? null : first.value();
            Object right = last == null ? null : last.value();
            Object current = ours == null ? null : ours.value();
            if (!Objects.equals(left, right) || (threeWay && !Objects.equals(left, current))) {
                Value label = last != null ? last : first != null ? first : ours;
                fields.add(new MergeField(key.kind(), label.name(), left, current, right));
            }
        }
        return fields;
    }

    private static boolean compareOrder(Location before, Location after, Location target, boolean threeWay, List<MergeField> fields) {
        var from = children(before);
        var to = children(after);
        var ours = children(target);
        var roles = new LinkedHashSet<>(from.keySet());
        roles.addAll(to.keySet());
        roles.addAll(ours.keySet());
        boolean incoming = false;
        for (Feature role : roles) {
            var left = from.getOrDefault(role, List.of());
            var right = to.getOrDefault(role, List.of());
            var current = ours.getOrDefault(role, List.of());
            boolean reordered = reordered(left, right);
            if (reordered || (threeWay && reordered(left, current))) {
                fields.add(new MergeField("Containment", role.name() + " order", left, threeWay ? current : null, right));
            }
            incoming |= reordered;
        }
        return incoming;
    }

    private static Map<Feature, List<String>> children(Location location) {
        if (location == null || location.node().children().isEmpty()) return Map.of();
        var roles = new LinkedHashMap<Feature, List<String>>();
        for (Child child : location.node().children()) {
            roles.computeIfAbsent(child.role(), ignored -> new ArrayList<>()).add(child.node().id());
        }
        return roles;
    }

    // Insertions and deletions appear on their own nodes. Compare only the order of surviving siblings.
    private static boolean reordered(List<String> before, List<String> after) {
        if (before.equals(after) || before.size() < 2 || after.size() < 2) return false;
        var positions = new HashMap<String, Integer>();
        for (int i = 0; i < before.size(); i++) positions.put(before.get(i), i);
        int last = -1;
        for (String id : after) {
            Integer index = positions.get(id);
            if (index != null) {
                if (index < last) return true;
                last = index;
            }
        }
        return false;
    }
}
