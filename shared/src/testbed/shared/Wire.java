package testbed.shared;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.util.List;

public final class Wire {
    public static final Gson JSON = new GsonBuilder().serializeNulls().disableHtmlEscaping().create();

    private Wire() {}

    public record Feature(String id, String name) {}
    public record Property(Feature feature, String value) {}
    /** A null model denotes the containing model. A null node denotes a name-based reference. */
    public record Target(String model, String node, String hint) {}
    public record Association(Feature feature, Target target) {}
    public record Child(Feature role, Node node) {}
    public record Node(String id, Feature concept, List<Property> properties, List<Association> references, List<Child> children) {
        public Node {
            properties = properties == null ? List.of() : List.copyOf(properties);
            references = references == null ? List.of() : List.copyOf(references);
            children = children == null ? List.of() : List.copyOf(children);
        }
    }
    public record Root(String folder, Node tree) {}
    public record RootSummary(String id, String folder, String label, String concept) {}
    public record Repository(String id, String name, String model) {}
    public record Branch(String id, String name, String head) {}
    public record Experiment(String id, String name, String backend, String editorUrl, String inspectorUrl) {}
    public record Experiments(Experiment current, List<Experiment> items) {}
    public record Commit(String id, String parent, String message, String time, int edits, List<String> parents) {
        public Commit {
            parents = parents == null ? (parent == null ? List.of() : List.of(parent)) : List.copyOf(parents);
        }
        public Commit(String id, String parent, String message, String time, int edits) {
            this(id, parent, message, time, edits, null);
        }
    }
    public record Page<T>(List<T> items, int offset, int limit, boolean more) {
        public static <T> Page<T> of(List<T> items, int offset, int limit) {
            return new Page<>(List.copyOf(items.subList(0, Math.min(items.size(), limit))), offset, limit, items.size() > limit);
        }
    }
    public record State(String epoch, long revision, String head, long pendingEdits, int changedRoots, boolean busy) {}
    public record Snapshot(String model, State state, List<Root> roots) {}
    public record Edit(String kind, String node, String parent, Feature feature, String before,
                       String value, Target target, Node tree, String folder) {
        public static Edit add(String parent, Feature role, String before, Node tree, String folder) {
            return new Edit("add", tree.id(), parent, role, before, null, null, tree, folder);
        }
        public static Edit remove(String node) {
            return new Edit("remove", node, null, null, null, null, null, null, null);
        }
        public static Edit property(String node, Feature feature, String value) {
            return new Edit("property", node, null, feature, null, value, null, null, null);
        }
        public static Edit reference(String node, Feature feature, Target target) {
            return new Edit("reference", node, null, feature, null, null, target, null, null);
        }
        public static Edit folder(String node, String folder) {
            return new Edit("folder", node, null, null, null, null, null, null, folder);
        }
    }
    public record Batch(String id, String epoch, long revision, List<Edit> edits, boolean allowRebase) {
        public Batch { edits = List.copyOf(edits); }
        public Batch(String id, String epoch, long revision, List<Edit> edits) {
            this(id, epoch, revision, edits, false);
        }
    }
    public record BatchResult(String id, State state, List<Edit> changes, List<String> roots) {}
    public record Feed(State state, List<BatchResult> batches, boolean reload) {}
    public record Publish(String epoch, long revision, String head, String message) {}
    public record Merge(String epoch, long revision, String head, String source, String sourceHead, String message) {}
    public record Published(Commit commit, State state) {}
    public record MergeRootChange(RootSummary root, String kind) {}
    public record MergeConflict(String root, String node, String message) {}
    /** Published changes compare before and after. A blocked merge compares base to source and includes the target head. */
    public record MergeReport(String status, String before, String after, String target,
                              List<MergeRootChange> roots, List<MergeConflict> conflicts) {}
    public record Merged(Commit commit, State state, MergeReport report) {}
    public record MergeField(String kind, String name, Object before, Object target, Object after) {}
    public record MergeNode(String id, String label, String concept, int depth, String kind, List<MergeField> fields) {}
}
