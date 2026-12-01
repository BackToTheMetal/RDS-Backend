package testbed.server;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class Routes implements HttpApp.Handler {
    @FunctionalInterface interface Endpoint { Object handle(Call call) throws IOException; }

    record Call(HttpApp.Request request, Map<String, String> parameters) {
        String path(String name) { return parameters.get(name); }
        String query(String name) { return request.query().get(name); }
        String query(String name, String fallback) { return request.query().getOrDefault(name, fallback); }
        int offset() { return request.offset(); }
        int limit() { return request.limit(); }
        <T> T body(Class<T> type) throws IOException { return request.body(type); }
    }

    private record Route(String method, List<String> pattern, Endpoint endpoint) {
        Map<String, String> match(HttpApp.Request request) {
            if (!method.equals(request.method()) || pattern.size() != request.path().size()) return null;
            Map<String, String> parameters = new HashMap<>();
            for (int i = 0; i < pattern.size(); i++) {
                String expected = pattern.get(i);
                String found = request.path().get(i);
                if (found.isEmpty()) return null;
                if (expected.startsWith(":")) parameters.put(expected.substring(1), found);
                else if (!expected.equals(found)) return null;
            }
            return parameters;
        }
    }

    private final List<Route> routes = new ArrayList<>();

    void get(String pattern, Endpoint handler) { add("GET", pattern, handler); }
    void post(String pattern, Endpoint handler) { add("POST", pattern, handler); }
    void delete(String pattern, Endpoint handler) { add("DELETE", pattern, handler); }

    private void add(String method, String pattern, Endpoint handler) {
        routes.add(new Route(method, List.of(pattern.substring(1).split("/")), handler));
    }

    @Override public Object handle(HttpApp.Request request) throws IOException {
        for (Route route : routes) {
            var parameters = route.match(request);
            if (parameters != null) return route.endpoint().handle(new Call(request, parameters));
        }
        throw Problem.missing("Endpoint was not found.");
    }
}
