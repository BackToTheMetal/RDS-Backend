package testbed.server;

import com.google.gson.JsonObject;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import static testbed.shared.Wire.*;

final class EditorRoutes {
    private record Fork(String name, String commit) {}
    private record BatchRequest(String id, String epoch, Long revision, List<Edit> edits, boolean allowRebase) {}
    private record CommitRequest(String epoch, Long revision, String head, String message) {}
    private record MergeRequest(String epoch, Long revision, String head, String source, String sourceHead, String message) {}
    private record Discard(String epoch, Long revision) {}
    private record Workload(String repository, String branch, Integer count, Integer changes, String seed) {}

    private EditorRoutes() {}

    static Routes create(Workspace workspace, Experiments experiments) {
        var routes = new Routes();
        routes.get("/health", r -> Map.of("status", "ready", "mps", "2026.1.2"));
        routes.get("/experiments", r -> experiments);
        routes.post("/experiments/setup", r -> { r.body(JsonObject.class); return workspace.setup(); });
        routes.post("/experiments/clear", r -> { r.body(JsonObject.class); return Map.of("deletedRepositories", workspace.clear()); });
        routes.post("/experiments/generate-roots", r -> generate(workspace, r.body(Workload.class), Workloads.Kind.ROOTS));
        routes.post("/experiments/generate-commits", r -> generate(workspace, r.body(Workload.class), Workloads.Kind.COMMITS));
        routes.get("/experiments/jobs/:id", r -> workspace.job(r.path("id")));

        String repository = "/repositories/:repo";
        String branches = repository + "/branches";
        String branch = branches + "/:branch";
        String commit = repository + "/commits/:commit";
        String copy = branch + "/working-copy";

        routes.get("/repositories", r -> workspace.repositories());
        routes.get(branches, r -> workspace.branches(r.path("repo")));
        routes.post(branches, r -> {
            var data = r.body(Fork.class);
            return workspace.createBranch(r.path("repo"), data.name(), required(data.commit(), "Commit"));
        });
        routes.delete(branch, r -> {
            String revision = r.query("revision");
            workspace.deleteBranch(r.path("repo"), r.path("branch"), required(r.query("head"), "Expected branch head"),
                    discard(r.query("discard", "false")), r.query("epoch"), revision == null ? -1 : nonnegative(Long.parseLong(revision), "revision"));
            return Map.of("deleted", true);
        });
        routes.get(branch + "/commits", r -> workspace.commits(r.path("repo"), r.path("branch"), r.offset(), r.limit()));
        routes.get(branch + "/roots", r -> workspace.branchRoots(r.path("repo"), r.path("branch"), r.offset(), r.limit()));
        routes.get(branch + "/roots/:root", r -> workspace.branchRoot(r.path("repo"), r.path("branch"), r.path("root")));
        routes.post(branch + "/merge", r -> {
            var data = r.body(MergeRequest.class);
            return workspace.merge(r.path("repo"), r.path("branch"), new Merge(required(data.epoch(), "Epoch"),
                    nonnegative(data.revision(), "Revision"), required(data.head(), "Expected branch head"), data.source(), data.sourceHead(), data.message()));
        });
        routes.get(repository + "/merge-details/:root", r -> workspace.mergeDetails(r.path("repo"), r.path("root"),
                required(r.query("before"), "Before revision"), required(r.query("after"), "After revision"), r.query("target")));
        routes.get(commit, r -> workspace.commit(r.path("repo"), r.path("commit")));
        routes.get(commit + "/roots", r -> workspace.committedRoots(r.path("repo"), r.path("commit"), r.offset(), r.limit()));
        routes.get(commit + "/roots/:root", r -> workspace.committedRoot(r.path("repo"), r.path("commit"), r.path("root")));
        routes.get(commit + "/nodes/:node", r -> workspace.committedNode(r.path("repo"), r.path("commit"), r.path("node")));

        routes.get(copy, r -> workspace.state(r.path("repo"), r.path("branch")));
        routes.get(copy + "/snapshot", r -> workspace.snapshot(r.path("repo"), r.path("branch")));
        routes.get(copy + "/changes", r -> workspace.changes(r.path("repo"), r.path("branch"), r.query("epoch"),
                nonnegative(Long.parseLong(r.query("since", "0")), "since")));
        routes.get(copy + "/roots", r -> workspace.roots(r.path("repo"), r.path("branch"), r.offset(), r.limit()));
        routes.get(copy + "/roots/:root", r -> workspace.root(r.path("repo"), r.path("branch"), r.path("root")));
        routes.get(copy + "/nodes/:node", r -> workspace.node(r.path("repo"), r.path("branch"), r.path("node")));
        routes.get(copy + "/nodes/:node/targets", r -> workspace.targets(r.path("repo"), r.path("branch"), r.path("node"),
                required(r.query("ref"), "Reference feature"), r.query("q", "")));
        routes.post(copy + "/edits", r -> workspace.edit(r.path("repo"), r.path("branch"), batch(r.body(BatchRequest.class))));
        routes.post(copy + "/commit", r -> {
            var data = r.body(CommitRequest.class);
            return workspace.publish(r.path("repo"), r.path("branch"), new Publish(required(data.epoch(), "Epoch"),
                    nonnegative(data.revision(), "Revision"), required(data.head(), "Expected branch head"), data.message()));
        });
        routes.post(copy + "/discard", r -> {
            var data = r.body(Discard.class);
            return workspace.discard(r.path("repo"), r.path("branch"), required(data.epoch(), "Epoch"), nonnegative(data.revision(), "Revision"));
        });
        return routes;
    }

    private static Batch batch(BatchRequest data) {
        String id = required(data.id(), "Batch ID");
        if (data.edits() == null || data.edits().stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("Edits must be a list of objects.");
        }
        return new Batch(id, required(data.epoch(), "Epoch"), nonnegative(data.revision(), "Revision"), data.edits(), data.allowRebase());
    }

    private static Workloads.Job generate(Workspace workspace, Workload data, Workloads.Kind kind) {
        boolean roots = kind == Workloads.Kind.ROOTS;
        return workspace.generate(required(data.repository(), "Repository"), required(data.branch(), "Branch"), kind,
                bounded(data.count(), roots ? 5000 : 10, roots ? 100_000 : 10_000, "Count"),
                roots ? 0 : bounded(data.changes(), 5, 10_000, "Edits per commit"), data.seed());
    }

    private static String required(String value, String name) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " is required.");
        return value;
    }

    private static long nonnegative(Long value, String name) {
        if (value == null || value < 0) throw new IllegalArgumentException(name + " must be nonnegative.");
        return value;
    }

    private static boolean discard(String value) {
        if ("true".equalsIgnoreCase(value)) return true;
        if ("false".equalsIgnoreCase(value)) return false;
        throw new IllegalArgumentException("Discard must be true or false.");
    }

    private static int bounded(Integer value, int fallback, int max, String label) {
        int actual = value == null ? fallback : value;
        if (actual < 1 || actual > max) throw new IllegalArgumentException(label + " must be between 1 and " + max + ".");
        return actual;
    }
}
