package testbed.server;

import java.util.LinkedHashMap;

final class CommittedViews implements AutoCloseable {
    private static final int CACHE_SIZE = 2;
    private record Key(String repository, String commit) {}

    private final Store store;
    private final AgreementRuntime runtime;
    private final AgreementEditing editing;
    private final LinkedHashMap<Key, RevisionModel> cache = new LinkedHashMap<>(4, 0.75f, true);

    CommittedViews(Store store, AgreementRuntime runtime, AgreementEditing editing) {
        this.store = store;
        this.runtime = runtime;
        this.editing = editing;
    }

    synchronized AgreementEditing.Details details(String repository, String commit, String node) {
        var key = new Key(repository, commit);
        var view = cache.get(key);
        if (view == null) {
            var identity = store.repository(repository);
            var roots = store.snapshot(repository, commit);
            view = runtime.write(() -> RevisionModel.restore(runtime, identity, roots));
            cache.put(key, view);
            if (cache.size() > CACHE_SIZE) {
                var previous = cache.pollFirstEntry().getValue();
                runtime.write(() -> { previous.close(); return null; });
            }
        }
        var model = view.model;
        return runtime.read(() -> editing.details(model, node));
    }

    @Override public synchronized void close() {
        runtime.write(() -> {
            cache.values().forEach(RevisionModel::close);
            cache.clear();
            return null;
        });
    }
}
