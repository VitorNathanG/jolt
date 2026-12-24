package jolt.web;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/** Immutable request with its complete body. */
public final class HttpRequest {
    private final String method;
    private final String path;
    private final Map<String, List<String>> query;
    private final HttpHeaders headers;
    private final byte[] body;

    public HttpRequest(String method, String path, Map<String, List<String>> query,
                       HttpHeaders headers, byte[] body) {
        this.method = Objects.requireNonNull(method, "method");
        this.path = Objects.requireNonNull(path, "path");
        this.query = query.entrySet().stream()
                .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, values -> List.copyOf(values.getValue())));
        this.headers = Objects.requireNonNull(headers, "headers");
        this.body = body.clone();
    }

    public String method() { return method; }
    public String path() { return path; }
    /** All values of each name, in the order of the request. The value of a name without = is empty. */
    public Map<String, List<String>> query() { return query; }
    public HttpHeaders headers() { return headers; }

    /** The first value of the name, which can be empty, or the fallback if the name has no values. */
    public String query(String name, String fallback) {
        List<String> values = query.getOrDefault(name, List.of());
        return values.isEmpty() ? fallback : values.getFirst();
    }

    public byte[] body() { return body.clone(); }

    public String bodyText() { return bodyText(StandardCharsets.UTF_8); }

    public String bodyText(Charset charset) { return new String(body(), charset); }
}
