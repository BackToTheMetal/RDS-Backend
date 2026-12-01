package testbed.plugin;

import com.google.gson.JsonObject;
import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Type;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static testbed.shared.Wire.*;

final class SyncClient {
    static final class Failure extends IOException {
        final int status;
        Failure(int status, String message) { super(message); this.status = status; }
    }

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    final String url;

    SyncClient(String address) {
        url = address.strip().replaceFirst("/+$", "");
        var uri = URI.create(url);
        if (!List.of("http", "https").contains(uri.getScheme()) || uri.getHost() == null
                || uri.getUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("Enter an HTTP or HTTPS backend URL.");
        }
    }

    Experiments experiments() throws IOException, InterruptedException {
        try {
            return exchange("/experiments", null, Experiments.class);
        } catch (Failure failure) {
            if (failure.status == 404) return null;
            throw failure;
        }
    }

    List<Repository> repositories() throws IOException, InterruptedException {
        return exchange("/repositories", null, new TypeToken<List<Repository>>(){}.getType());
    }
    List<Branch> branches(String repo) throws IOException, InterruptedException {
        return exchange("/repositories/" + encode(repo) + "/branches", null, new TypeToken<List<Branch>>(){}.getType());
    }
    Snapshot snapshot(String path) throws IOException, InterruptedException { return exchange(path + "/snapshot", null, Snapshot.class); }
    BatchResult edit(String path, Batch batch) throws IOException, InterruptedException { return exchange(path + "/edits", batch, BatchResult.class); }
    Published commit(String path, Publish publish) throws IOException, InterruptedException { return exchange(path + "/commit", publish, Published.class); }
    Feed changes(String path, State state) throws IOException, InterruptedException {
        return exchange(path + "/changes?since=" + state.revision() + "&epoch=" + encode(state.epoch()), null, Feed.class);
    }

    static String path(String repo, String branch) {
        return "/repositories/" + encode(repo) + "/branches/" + encode(branch) + "/working-copy";
    }

    private <T> T exchange(String path, Object body, Type responseType) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create(url + "/api" + path)).timeout(Duration.ofSeconds(90)).header("Accept", "application/json");
        if (body != null) request.header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.toJson(body), StandardCharsets.UTF_8));
        var response = http.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
        try (var reader = new InputStreamReader(response.body(), StandardCharsets.UTF_8)) {
            if (response.statusCode() / 100 != 2) {
                String error = "Backend returned HTTP " + response.statusCode();
                try {
                    var payload = JSON.fromJson(reader, JsonObject.class);
                    if (payload != null && payload.has("error")) error = payload.get("error").getAsString();
                } catch (RuntimeException ignored) { }
                throw new Failure(response.statusCode(), error);
            }
            return JSON.fromJson(reader, responseType);
        }
    }

    private static String encode(String id) { return URLEncoder.encode(id, StandardCharsets.UTF_8); }
}
