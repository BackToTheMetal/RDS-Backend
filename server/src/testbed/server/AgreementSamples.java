package testbed.server;

import testbed.shared.ModelTree;
import testbed.shared.NodeCodec;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;

import static testbed.shared.Wire.*;

final class AgreementSamples {
    private static final List<String> FOLDERS = List.of("Residential/Standard", "Residential/Low income", "Commercial", "Pilot programs");
    private final AgreementRuntime runtime;
    private final AgreementEditing editing;

    AgreementSamples(AgreementRuntime runtime, AgreementEditing editing) {
        this.runtime = runtime;
        this.editing = editing;
    }

    List<Store.Change> initialRoots(Repository repository) {
        return roots(repository, 0, FOLDERS.size(), i -> i < 2 ? template(i) : template(i) + " " + (i + 1));
    }

    List<Store.Change> generatedRoots(Repository repository, int start, int end, String jobId) {
        return roots(repository, start, end, i -> template(i) + " " + jobId.substring(0, 8) + "-" + (i + 1));
    }

    private List<Store.Change> roots(Repository repository, int start, int end, IntFunction<String> name) {
        return runtime.write(() -> {
            var view = runtime.revision(repository);
            try {
                var result = new ArrayList<Store.Change>(end - start);
                for (int i = start; i < end; i++) {
                    String folder = FOLDERS.get(i % FOLDERS.size());
                    var edit = Edit.add(null, null, null, runtime.plan(view.model, template(i), name.apply(i)), folder);
                    editing.validate(view.model, edit);
                    ModelTree.apply(view.model, edit);
                    var root = ModelTree.require(view.model, edit.node());
                    result.add(Store.Change.put(ModelTree.summary(root), NodeCodec.encode(root)));
                }
                return result;
            } finally {
                view.close();
            }
        });
    }

    private static String template(int index) { return index % 2 == 0 ? "Regular" : "LowPay"; }
}
