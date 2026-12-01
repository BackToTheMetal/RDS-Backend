package testbed.server;

import com.google.gson.reflect.TypeToken;

import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static testbed.shared.Wire.*;

final class BlockLayout {
    static final int DEFAULT_TARGET_BYTES = 1024;
    private static final long ORDER_GAP = 1L << 32;
    private static final Type BLOCK_TYPE = new TypeToken<Map<String, NodeRecord>>() {}.getType();
    static final Type PROPERTY_TYPE = new TypeToken<List<Property>>() {}.getType();
    private final int targetBytes;

    // The ID is the JSON object key. Older records use null to refer to node_values.
    record NodeRecord(Feature concept, List<Property> properties, List<Association> references,
                      String parent, Feature role, long order) {}
    record Block(Map<String, NodeRecord> nodes) {
        Block { nodes = Collections.unmodifiableMap(new TreeMap<>(nodes)); }
        String json() { return JSON.toJson(nodes, BLOCK_TYPE); }
        static Block parse(String json) { return new Block(JSON.fromJson(json, BLOCK_TYPE)); }
    }
    record Layout(Map<String, Block> blocks, Map<String, List<Property>> values) {
        static Layout empty() { return new Layout(new LinkedHashMap<>(), new LinkedHashMap<>()); }
        boolean hasExternalValues() {
            return blocks.values().stream().flatMap(block -> block.nodes().values().stream())
                    .anyMatch(node -> node != null && node.properties() == null);
        }
    }

    private record Pending(Node node, String parent, Feature role, long order) {}
    private static final class Candidate {
        final String id;
        final NodeRecord node;
        final long cost;
        final boolean leaf;
        long subtreeCost;
        int end;

        Candidate(String id, NodeRecord node, long cost, boolean leaf, int end) {
            this.id = id;
            this.node = node;
            this.cost = cost;
            this.leaf = leaf;
            this.subtreeCost = cost;
            this.end = end;
        }
    }

    BlockLayout(int targetBytes) {
        if (targetBytes < 1) throw new IllegalArgumentException("Block payload target must be positive.");
        this.targetBytes = targetBytes;
    }

    Layout plan(Node root, Layout previous) {
        var output = Layout.empty();
        var priorNodes = new HashMap<String, NodeRecord>();
        previous.blocks().values().forEach(block -> priorNodes.putAll(block.nodes()));
        var ordered = flatten(root, priorNodes);
        var pages = pack(ordered, previous.blocks());
        for (var page : pages) {
            String anchor = page.getFirst().id;
            var records = new TreeMap<String, NodeRecord>();
            for (var item : page) records.put(item.id, item.node);
            output.blocks().put(anchor, new Block(records));
        }
        return output;
    }

    private List<Candidate> flatten(Node root, Map<String, NodeRecord> previous) {
        var nodes = new HashMap<String, Candidate>();
        var ordered = new ArrayList<Candidate>();
        var pending = new ArrayDeque<Pending>();
        pending.push(new Pending(root, null, null, 0));
        while (!pending.isEmpty()) {
            var item = pending.pop();
            var node = item.node();
            var record = new NodeRecord(node.concept(), node.properties(), node.references(),
                    item.parent(), item.role(), item.order());
            long cost = entryCost(node.id(), record);
            var candidate = new Candidate(node.id(), record, cost, node.children().isEmpty(), ordered.size() + 1);
            if (nodes.put(node.id(), candidate) != null) throw new IllegalArgumentException("Duplicate node ID " + node.id() + ".");
            ordered.add(candidate);

            long[] keys = siblingOrder(node.id(), node.children(), previous);
            for (int index = node.children().size() - 1; index >= 0; index--) {
                var child = node.children().get(index);
                pending.push(new Pending(child.node(), node.id(), child.role(), keys[index]));
            }
        }
        for (var item : ordered.reversed()) {
            if (item.node.parent() == null) continue;
            var parent = nodes.get(item.node.parent());
            parent.subtreeCost += item.subtreeCost;
            parent.end = Math.max(parent.end, item.end);
        }
        return ordered;
    }

    private List<List<Candidate>> pack(List<Candidate> ordered, Map<String, Block> previous) {
        int[] nextAnchor = new int[ordered.size()];
        int boundary = ordered.size();
        for (int index = ordered.size() - 1; index >= 0; index--) {
            nextAnchor[index] = boundary;
            if (previous.containsKey(ordered.get(index).id)) boundary = index;
        }
        var pages = new ArrayList<List<Candidate>>();
        List<Candidate> page = new ArrayList<>();
        long bytes = 1;
        for (int index = 0; index < ordered.size();) {
            var node = ordered.get(index);
            boolean whole = 1 + node.subtreeCost <= targetBytes && nextAnchor[index] >= node.end;
            int end = whole ? node.end : index + 1;
            long needed = whole ? node.subtreeCost : node.cost;
            if (!page.isEmpty() && (bytes + needed > targetBytes || previous.containsKey(node.id))) {
                pages.add(page);
                page = new ArrayList<>();
                bytes = 1;
            }
            // An oversized node fills its own block because either neighbor would cross the target.
            page.addAll(ordered.subList(index, end));
            bytes += needed;
            index = end;
        }
        if (!page.isEmpty()) pages.add(page);
        if (previous.isEmpty() && pages.size() > 1) balanceSiblingTail(pages.get(pages.size() - 2), pages.getLast());
        return pages;
    }

    private void balanceSiblingTail(List<Candidate> previous, List<Candidate> tail) {
        var last = tail.getFirst();
        if (tail.size() != 1 || !last.leaf || last.node.parent() == null) return;
        long left = 1 + previous.stream().mapToLong(node -> node.cost).sum();
        long right = 1 + last.cost;
        while (previous.size() > 1) {
            var node = previous.getLast();
            if (!node.leaf || !last.node.parent().equals(node.node.parent())
                    || right + node.cost > targetBytes || right + node.cost > left - node.cost) break;
            tail.addFirst(previous.removeLast());
            left -= node.cost;
            right += node.cost;
        }
    }

    // Each entry includes its separator. The page starts with a net cost of one for braces minus the final separator.
    private static long entryCost(String id, NodeRecord node) {
        return (long)bytes(JSON.toJson(id)) + 2 + bytes(JSON.toJson(node));
    }

    static int bytes(String json) { return json.getBytes(StandardCharsets.UTF_8).length; }

    private static long[] siblingOrder(String parent, List<Child> children, Map<String, NodeRecord> previous) {
        long[] oldKeys = new long[children.size()];
        for (int index = 0; index < children.size(); index++) {
            var priorNode = previous.get(children.get(index).node().id());
            if (priorNode != null && parent.equals(priorNode.parent())) oldKeys[index] = priorNode.order();
        }
        long[] keys = retainedKeys(oldKeys);
        long lower = 0;
        for (int start = 0; start < keys.length;) {
            int next = start;
            while (next < keys.length && keys[next] == 0) next++;
            int gap = next - start;
            long step = next == keys.length ? Math.min(ORDER_GAP, (Long.MAX_VALUE - lower) / (gap + 1L))
                    : (keys[next] - lower) / (gap + 1L);
            if (gap > 0 && step == 0) {
                // The local order keys have run out of space.
                for (int index = 0; index < keys.length; index++) keys[index] = (index + 1L) * ORDER_GAP;
                return keys;
            }
            for (int index = start; index < next; index++) keys[index] = lower + (index - start + 1L) * step;
            if (next == keys.length) break;
            lower = keys[next];
            start = next + 1;
        }
        return keys;
    }

    private static long[] retainedKeys(long[] oldKeys) {
        // Keep a longest increasing subsequence, so moving one sibling leaves other order keys in place.
        int[] ends = new int[oldKeys.length];
        int[] predecessor = new int[oldKeys.length];
        int length = 0;
        for (int index = 0; index < oldKeys.length; index++) {
            if (oldKeys[index] == 0) continue;
            int low = 0, high = length;
            while (low < high) {
                int middle = (low + high) >>> 1;
                if (oldKeys[ends[middle]] < oldKeys[index]) low = middle + 1;
                else high = middle;
            }
            predecessor[index] = low == 0 ? -1 : ends[low - 1];
            ends[low] = index;
            if (low == length) length++;
        }
        long[] kept = new long[oldKeys.length];
        for (int index = length == 0 ? -1 : ends[length - 1]; index >= 0; index = predecessor[index]) {
            kept[index] = oldKeys[index];
        }
        return kept;
    }

    static Node reconstruct(String root, Layout layout) {
        var records = new HashMap<String, NodeRecord>();
        var blockByNode = new HashMap<String, String>();
        var children = new HashMap<String, List<String>>();
        var external = new HashSet<String>();
        for (var block : layout.blocks().entrySet()) {
            check(block.getValue().nodes().containsKey(block.getKey()), root, "block anchor is missing");
            for (var entry : block.getValue().nodes().entrySet()) {
                String id = entry.getKey();
                var node = entry.getValue();
                check(node != null && node.concept() != null && node.references() != null, root, "node record is incomplete");
                check(records.put(id, node) == null, root, "duplicate node " + id);
                blockByNode.put(id, block.getKey());
                if (node.properties() == null) external.add(id);
                if (node.parent() == null) {
                    check(id.equals(root) && node.order() == 0 && node.role() == null, root, "unexpected root node " + id);
                } else {
                    check(node.order() > 0 && node.role() != null, root, "invalid containment for node " + id);
                    children.computeIfAbsent(node.parent(), ignored -> new ArrayList<>()).add(id);
                }
            }
        }
        check(records.containsKey(root) && records.get(root).parent() == null, root, "root node is missing");
        check(external.equals(layout.values().keySet()), root, "separate property values differ from their node records");
        Comparator<String> byOrder = Comparator.<String>comparingLong(id -> records.get(id).order()).thenComparing(Comparator.naturalOrder());
        children.values().forEach(siblings -> siblings.sort(byOrder));

        var ordered = new ArrayList<String>();
        var seenBlocks = new HashSet<String>();
        var pending = new ArrayDeque<String>();
        pending.push(root);
        String activeBlock = null;
        while (!pending.isEmpty()) {
            String id = pending.pop();
            String block = blockByNode.get(id);
            if (!block.equals(activeBlock)) {
                check(block.equals(id) && seenBlocks.add(block), root, "block " + block + " is out of tree order");
                activeBlock = block;
            }
            ordered.add(id);
            for (String child : children.getOrDefault(id, List.of()).reversed()) pending.push(child);
        }
        check(ordered.size() == records.size(), root, "containment is disconnected or cyclic");

        var assembled = new HashMap<String, Node>();
        for (String id : ordered.reversed()) {
            var record = records.get(id);
            var nested = children.getOrDefault(id, List.of()).stream()
                    .map(child -> new Child(records.get(child).role(), assembled.get(child))).toList();
            var properties = record.properties() == null ? layout.values().get(id) : record.properties();
            assembled.put(id, new Node(id, record.concept(), properties, record.references(), nested));
        }
        return assembled.get(root);
    }

    static void validateMerged(String root, Layout layout, Map<String, String> nodes, List<MergeConflict> conflicts) {
        try {
            reconstruct(root, layout);
        } catch (IllegalStateException invalid) {
            conflicts.add(new MergeConflict(root, null, invalid.getMessage()));
            return;
        }
        for (var block : layout.blocks().values()) {
            for (String id : block.nodes().keySet()) MergeReports.checkIdentity(root, id, nodes, conflicts);
        }
    }

    private static void check(boolean valid, String root, String reason) {
        if (!valid) throw new IllegalStateException("Invalid block tree " + root + ": " + reason + ".");
    }
}
