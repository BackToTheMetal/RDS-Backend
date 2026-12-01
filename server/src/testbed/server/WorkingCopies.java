package testbed.server;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Function;
import java.util.function.Supplier;

import static testbed.shared.Wire.*;

final class WorkingCopies implements AutoCloseable {
    record Key(String repository, String branch) {}

    private final Store store;
    private final AgreementRuntime runtime;
    private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock(true);
    private final Map<Key, BranchSession> branches = new ConcurrentHashMap<>();
    private boolean closed;

    WorkingCopies(Store store, AgreementRuntime runtime) {
        this.store = store;
        this.runtime = runtime;
    }

    <T> T active(Supplier<T> operation) {
        var lock = lifecycle.readLock();
        lock.lock();
        try {
            if (closed) throw new Problem(503, "The editor is shutting down.");
            return operation.get();
        } finally {
            lock.unlock();
        }
    }

    <T> T onBranch(Key key, Function<BranchSession, T> operation) {
        return withSession(key, session -> {
            synchronized (session) { return operation.apply(session); }
        });
    }

    <T> T withSession(Key key, Function<BranchSession, T> operation) {
        return active(() -> {
            // Pin the session through preparation as well as operations under its monitor.
            BranchSession session = branches.compute(key, (branch, existing) -> {
                if (existing == null) existing = new BranchSession(branch);
                existing.users++;
                return existing;
            });
            try {
                return operation.apply(session);
            } finally {
                branches.compute(key, (branch, existing) -> --existing.users == 0 && existing.draft == null ? null : existing);
            }
        });
    }

    int reset(Runnable closeHistory) {
        var lock = lifecycle.writeLock();
        lock.lock();
        try {
            if (closed) throw new Problem(503, "The editor is shutting down.");
            for (BranchSession branch : branches.values()) branch.draft.assertAvailable();
            int deleted = store.clear();
            resetDrafts();
            closeHistory.run();
            return deleted;
        } finally {
            lock.unlock();
        }
    }

    private void resetDrafts() {
        for (BranchSession branch : branches.values()) branch.invalidate();
        branches.clear();
    }

    @Override public void close() {
        var lock = lifecycle.writeLock();
        lock.lock();
        try {
            closed = true;
            resetDrafts();
        } finally {
            lock.unlock();
        }
    }

    final class BranchSession {
        private final Key key;
        private int users;
        private Draft draft;

        private BranchSession(Key key) { this.key = key; }

        Branch current() { return store.branch(key.repository(), key.branch()); }
        Draft existing() { return draft; }

        Draft checkout(Branch current) {
            if (draft == null || (!draft.head().equals(current.head()) && !draft.hasChanges() && !draft.busy())) return reload(current);
            return draft;
        }

        Draft reload(Branch current) {
            var repository = store.repository(key.repository());
            var roots = store.snapshot(key.repository(), current.head());
            Draft replacement = runtime.write(() -> {
                var view = RevisionModel.restore(runtime, repository, roots);
                try {
                    return new Draft(view, current.head());
                } catch (RuntimeException | Error failure) {
                    view.close();
                    throw failure;
                }
            });
            replace(replacement);
            return replacement;
        }

        void invalidate() { replace(null); }

        private void replace(Draft replacement) {
            Draft previous = draft;
            draft = replacement;
            if (previous != null) runtime.write(() -> { previous.close(); return null; });
        }
    }
}
