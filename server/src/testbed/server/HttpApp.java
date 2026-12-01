package testbed.server;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import com.google.gson.Strictness;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

import static testbed.shared.Wire.JSON;

final class HttpApp implements AutoCloseable {
    private static final int BODY_LIMIT = 32 * 1024 * 1024;
    private static final Gson REQUEST_JSON = JSON.newBuilder().setStrictness(Strictness.STRICT).create();
    private static final Map<String, String> CONTENT_TYPES = Map.of("html", "text/html", "css", "text/css", "js", "text/javascript");
    @FunctionalInterface interface Handler { Object handle(Request request) throws IOException; }

    record Request(HttpExchange exchange, List<String> path, Map<String, String> query) {
        String method() { return exchange.getRequestMethod(); }
        int offset() { return parameter("offset", 0, 0, Integer.MAX_VALUE); }
        int limit() { return parameter("limit", 50, 1, 250); }
        private int parameter(String key, int fallback, int low, int high) {
            int value = Integer.parseInt(query.getOrDefault(key, Integer.toString(fallback)));
            if (value < low || value > high) throw new IllegalArgumentException(key + " must be between " + low + " and " + high + ".");
            return value;
        }
        <T> T body(Class<T> type) throws IOException {
            String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
            if (contentType == null || !"application/json".equals(contentType.split(";", 2)[0].strip().toLowerCase(Locale.ROOT))) {
                throw new Problem(415, "Send an application/json request.");
            }
            byte[] bytes = exchange.getRequestBody().readNBytes(BODY_LIMIT + 1);
            if (bytes.length > BODY_LIMIT) throw new Problem(413, "Request exceeds 32 MB.");
            T value = REQUEST_JSON.fromJson(new String(bytes, StandardCharsets.UTF_8), type);
            if (value == null) throw new IllegalArgumentException("Request body is required.");
            return value;
        }
    }

    private final HttpServer server;
    private final ExecutorService requests = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore apiRequests = new Semaphore(ServerLimits.httpMaxRequests());

    HttpApp(int port, String webRoot, Handler routes) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 64);
        server.setExecutor(requests);
        server.createContext("/api/", exchange -> api(exchange, routes));
        server.createContext("/", exchange -> assets(exchange, webRoot));
        server.start();
    }
    int port() { return server.getAddress().getPort(); }

    private void api(HttpExchange exchange, Handler routes) throws IOException {
        try (exchange) {
            if (!apiRequests.tryAcquire()) {
                exchange.getResponseHeaders().set("Retry-After", "1");
                writeJson(exchange, 503, Map.of("error", "The server is busy. Retry shortly."));
                return;
            }
            try {
                dispatch(exchange, routes);
            } finally {
                apiRequests.release();
            }
        }
    }

    private static void dispatch(HttpExchange exchange, Handler routes) throws IOException {
        Object payload;
        int status = 200;
        try {
            List<String> path = Arrays.stream(exchange.getRequestURI().getRawPath().substring(5).split("/"))
                    .map(segment -> decode(segment.replace("+", "%2B"))).toList();
            var request = new Request(exchange, path, parseQuery(exchange.getRequestURI().getRawQuery()));
            payload = routes.handle(request);
        } catch (Problem problem) {
            payload = problem.report == null ? Map.of("error", problem.getMessage())
                    : Map.of("error", problem.getMessage(), "report", problem.report);
            status = problem.status;
        } catch (IllegalArgumentException | JsonParseException problem) {
            payload = Map.of("error", problem.getMessage() == null ? "Invalid request." : problem.getMessage());
            status = 400;
        } catch (RuntimeException problem) {
            problem.printStackTrace(System.err);
            payload = Map.of("error", "The server could not complete this request. See the backend log.");
            status = 500;
        }
        writeJson(exchange, status, payload);
    }

    private static void writeJson(HttpExchange exchange, int status, Object payload) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.sendResponseHeaders(status, 0);
        try (var writer = new OutputStreamWriter(exchange.getResponseBody(), StandardCharsets.UTF_8)) {
            JSON.toJson(payload, writer);
        }
    }

    private void assets(HttpExchange exchange, String webRoot) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/")) path = "/index.html";
            String extension = path.substring(path.lastIndexOf('.') + 1);
            if (!exchange.getRequestMethod().equals("GET") || !path.matches("/[a-zA-Z0-9_-]+\\.(html|css|js)")) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            String resource = path.equals("/base.css") || path.equals("/common.js") ? "/web/shared" + path : "/web/" + webRoot + path;
            try (var body = HttpApp.class.getResourceAsStream(resource)) {
                if (body == null) {
                    exchange.sendResponseHeaders(404, -1);
                    return;
                }
                byte[] bytes = body.readAllBytes();
                exchange.getResponseHeaders().set("Content-Type", CONTENT_TYPES.get(extension) + "; charset=utf-8");
                exchange.getResponseHeaders().set("Cache-Control", "no-cache");
                exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
                exchange.getResponseHeaders().set("Content-Security-Policy", "default-src 'self'; object-src 'none'; frame-ancestors 'none'");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        }
    }

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> query = new HashMap<>();
        if (raw == null) return query;
        for (String pair : raw.split("&")) {
            String[] keyValue = pair.split("=", 2);
            query.put(decode(keyValue[0]), keyValue.length == 2 ? decode(keyValue[1]) : "");
        }
        return query;
    }
    private static String decode(String value) { return URLDecoder.decode(value, StandardCharsets.UTF_8); }
    @Override public void close() { server.stop(0); requests.shutdownNow(); }
}
