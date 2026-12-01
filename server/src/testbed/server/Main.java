package testbed.server;

import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;

public final class Main {
    private enum Mode { BOTH, EDITOR, INSPECTOR, PROBE }

    private Main() {}

    public static void main(String[] args) throws Exception {
        Mode mode = args.length == 0 ? Mode.BOTH : Mode.valueOf(args[0].toUpperCase(Locale.ROOT));
        Path sample = Path.of(System.getenv().getOrDefault("AGREEMENT_HOME", "C:/Work/MPSSamples/agreement"));
        if (mode == Mode.PROBE) {
            try (var agreement = new AgreementRuntime(sample)) { System.out.println(agreement.probe()); }
            return;
        }

        var experiments = ExperimentCatalog.load();
        var profile = experiments.current();
        try (var storage = StorageBackends.open(profile);
             var agreement = mode == Mode.INSPECTOR ? null : new AgreementRuntime(sample);
             var workspace = agreement == null ? null : new Workspace(storage.store(), agreement);
             var editor = workspace == null ? null : new HttpApp(ExperimentCatalog.localPort(profile.editorUrl()), "editor",
                     EditorRoutes.create(workspace, experiments));
             var inspector = mode == Mode.EDITOR ? null : new HttpApp(ExperimentCatalog.localPort(profile.inspectorUrl()), "inspector",
                     InspectorRoutes.create(storage.inspection(), experiments))) {
            if (editor != null) System.out.println(profile.name() + " · MPS Node Editor  " + profile.editorUrl() + "/");
            if (inspector != null) System.out.println(profile.name() + " · Database Inspector  " + profile.inspectorUrl() + "/");
            waitForShutdown();
        }
    }

    private static void waitForShutdown() throws InterruptedException {
        var stopping = new CountDownLatch(1);
        Thread main = Thread.currentThread();
        Thread shutdown = new Thread(() -> {
            stopping.countDown();
            try { main.join(5000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }, "testbed-shutdown");
        Runtime.getRuntime().addShutdownHook(shutdown);
        stopping.await();
    }
}
