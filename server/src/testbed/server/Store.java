package testbed.server;

import java.util.List;

import static testbed.shared.Wire.*;

/** Persistence adapters store revisions, root snapshots, and submitted working-copy edits. */
interface Store {
    record Change(RootSummary summary, String id, Node tree) {
        static Change remove(String id) { return new Change(null, id, null); }
        static Change put(RootSummary summary, Node tree) { return new Change(summary, summary.id(), tree); }
    }
    record MergeCommit(Commit commit, List<MergeRootChange> roots) {}

    List<Repository> repositories();
    List<Branch> branches(String repo);
    Repository repository(String repo);
    Branch branch(String repo, String branch);
    default String canonicalBranchId(String branch) { return branch; }
    Commit commit(String repo, String commit);
    Page<Commit> history(String repo, String head, int offset, int limit);
    Page<RootSummary> roots(String repo, String commit, int offset, int limit);
    Root findRoot(String repo, String commit, String root);
    default Root root(String repo, String commit, String root) {
        var found = findRoot(repo, commit, root);
        if (found == null) throw Problem.missing("Root was not found in this revision.");
        return found;
    }
    List<Root> snapshot(String repo, String commit);
    Branch initialize(Repository repo, List<Change> roots);
    Branch createBranch(String repo, String name, String commit);
    void deleteBranch(String repo, String branch, String expectedHead);
    void recordEdits(String repo, String branch, String head, Batch batch, List<Edit> applied);
    Commit publish(String repo, String branch, String expectedHead, String message, int edits, List<Change> roots);
    default Commit merge(String repo, String branch, String expectedHead, String source, String sourceHead, String message) {
        return mergeWithReport(repo, branch, expectedHead, source, sourceHead, message).commit();
    }
    MergeCommit mergeWithReport(String repo, String branch, String expectedHead, String source, String sourceHead, String message);
    int clear();
}
