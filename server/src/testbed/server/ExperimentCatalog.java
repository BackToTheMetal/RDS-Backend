package testbed.server;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.io.IOException;
import java.util.HashSet;
import java.util.List;

import static testbed.shared.Wire.*;

final class ExperimentCatalog {
    private ExperimentCatalog() {}

    static Experiments load() throws IOException {
        String file = System.getenv("TESTBED_EXPERIMENTS_FILE");
        List<Experiment> configured = file == null
                ? List.of(new Experiment("postgres", "PostgreSQL", "postgres", url(8080), url(8081)))
                : List.of(JSON.fromJson(Files.readString(Path.of(file)), Experiment[].class));
        var ids = new HashSet<String>();
        for (Experiment item : configured) {
            if (item.id() == null || !item.id().matches("[a-z][a-z0-9-]*") || !ids.add(item.id())
                    || item.name() == null || item.name().isBlank()
                    || !("postgres".equals(item.backend()) || "dolt".equals(item.backend()))) {
                throw new IllegalArgumentException("Invalid or duplicate experiment profile.");
            }
            localPort(item.editorUrl());
            localPort(item.inspectorUrl());
        }
        String selected = System.getenv().getOrDefault("TESTBED_EXPERIMENT", "postgres");
        Experiment profile = configured.stream().filter(item -> item.id().equals(selected)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown experiment " + selected + "."));
        var current = new Experiment(profile.id(), profile.name(), profile.backend(),
                url(port("TESTBED_EDITOR_PORT", profile.editorUrl())),
                url(port("TESTBED_INSPECTOR_PORT", profile.inspectorUrl())));
        return new Experiments(current, configured.stream().map(item -> item.id().equals(selected) ? current : item).toList());
    }

    static int localPort(String address) {
        URI uri = URI.create(address);
        if (!"http".equals(uri.getScheme()) || !"127.0.0.1".equals(uri.getHost()) || uri.getPort() < 1 || uri.getPort() > 65535
                || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                || (!uri.getPath().isEmpty() && !"/".equals(uri.getPath()))) {
            throw new IllegalArgumentException("Experiment URLs must be loopback HTTP origins with explicit ports.");
        }
        return uri.getPort();
    }

    private static int port(String key, String fallback) {
        return Integer.parseInt(System.getenv().getOrDefault(key, Integer.toString(localPort(fallback))));
    }

    private static String url(int port) { return "http://127.0.0.1:" + port; }
}
