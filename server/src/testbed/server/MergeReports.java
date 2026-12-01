package testbed.server;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

import static testbed.shared.Wire.*;

final class MergeReports {
    private MergeReports() {}

    static MergeRootChange change(RootSummary before, RootSummary after) {
        if (after == null) return new MergeRootChange(before, "deleted");
        return new MergeRootChange(after, before == null ? "added" : "modified");
    }

    static List<MergeRootChange> ordered(Collection<MergeRootChange> roots) {
        return roots.stream().sorted(Comparator.comparing((MergeRootChange change) -> change.root().folder())
                .thenComparing(change -> change.root().label()).thenComparing(change -> change.root().id())).toList();
    }

    static <T> List<MergeRootChange> changedRoots(Map<String, T> before, Map<String, T> after, Function<T, RootSummary> summary) {
        var changes = new ArrayList<MergeRootChange>();
        for (String id : keys(before, after)) {
            T left = before.get(id), right = after.get(id);
            if (!Objects.equals(left, right)) changes.add(change(left == null ? null : summary.apply(left),
                    right == null ? null : summary.apply(right)));
        }
        return changes;
    }

    static Problem rejected(String base, String source, String target, List<MergeRootChange> incoming,
                            List<MergeConflict> conflicts, Function<String, RootSummary> targetSummary) {
        var roots = new LinkedHashMap<String, MergeRootChange>();
        for (var change : incoming) roots.put(change.root().id(), change);
        for (var conflict : conflicts) {
            String id = conflict.root();
            if (id == null || roots.containsKey(id)) continue;
            RootSummary summary = targetSummary.apply(id);
            roots.put(id, new MergeRootChange(summary == null ? new RootSummary(id, "", id, "") : summary, null));
        }
        return new Problem(409, conflicts.getFirst().message(), new MergeReport("conflicted", base, source, target,
                ordered(roots.values()), List.copyOf(conflicts)));
    }

    static <T> T choose(T base, T target, T source, List<MergeConflict> conflicts,
                        String root, String node, String field) {
        if (Objects.equals(target, source) || Objects.equals(source, base)) return target;
        if (Objects.equals(target, base)) return source;
        conflicts.add(new MergeConflict(root, node, "Conflicting changes to " + field + "."));
        return target;
    }

    static RootSummary mergeSummary(RootSummary base, RootSummary target, RootSummary source, List<MergeConflict> conflicts) {
        String root = target.id();
        return new RootSummary(root,
                choose(base.folder(), target.folder(), source.folder(), conflicts, root, null, "the root folder"),
                choose(base.label(), target.label(), source.label(), conflicts, root, null, "the root label"),
                choose(base.concept(), target.concept(), source.concept(), conflicts, root, null, "the root concept"));
    }

    static Set<String> keys(Map<String, ?> first, Map<String, ?> second) {
        var result = new LinkedHashSet<>(first.keySet());
        result.addAll(second.keySet());
        return result;
    }

    static void checkTree(String root, Node tree, Map<String, String> nodes, List<MergeConflict> conflicts) {
        if (tree == null || !root.equals(tree.id())) {
            conflicts.add(new MergeConflict(root, null, "Merged root payload does not match its root ID."));
            return;
        }
        var pending = new ArrayDeque<Node>();
        pending.push(tree);
        while (!pending.isEmpty()) {
            Node node = pending.pop();
            checkIdentity(root, node.id(), nodes, conflicts);
            for (Child child : node.children()) pending.push(child.node());
        }
    }

    static void checkIdentity(String root, String node, Map<String, String> nodes, List<MergeConflict> conflicts) {
        String previous = node == null ? null : nodes.putIfAbsent(node, root);
        if (node == null || previous != null) {
            String message = "Merged node " + node + " has a missing or duplicate identity.";
            conflicts.add(new MergeConflict(root, node, message));
            if (previous != null && !previous.equals(root)) conflicts.add(new MergeConflict(previous, node, message));
        }
    }
}
