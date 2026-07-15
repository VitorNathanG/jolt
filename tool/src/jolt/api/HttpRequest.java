package jolt.api;

import java.util.Map;

/** Immutable request data passed from Jolt's stable HTTP host into reloadable code. */
public record HttpRequest(String method, String path, Map<String, String> query, String body) {
    public HttpRequest {
        query = Map.copyOf(query);
    }

    public String query(String name, String fallback) {
        return query.getOrDefault(name, fallback);
    }
}
