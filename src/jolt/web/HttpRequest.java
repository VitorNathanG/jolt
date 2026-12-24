package jolt.web;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;

/** Immutable request with its complete body. */
public final class HttpRequest {
    private final String method;
    private final String path;
    private final Map<String, String> query;
    private final HttpHeaders headers;
    private final byte[] body;

    public HttpRequest(String method, String path, Map<String, String> query,
                       HttpHeaders headers, byte[] body) {
        this.method = Objects.requireNonNull(method, "method");
        this.path = Objects.requireNonNull(path, "path");
        this.query = Map.copyOf(query);
        this.headers = Objects.requireNonNull(headers, "headers");
        this.body = body.clone();
    }

    public String method() { return method; }
    public String path() { return path; }
    public Map<String, String> query() { return query; }
    public HttpHeaders headers() { return headers; }

    public String query(String name, String fallback) { return query.getOrDefault(name, fallback); }

    public byte[] body() { return body.clone(); }

    public String bodyText() { return bodyText(StandardCharsets.UTF_8); }

    public String bodyText(Charset charset) { return new String(body(), charset); }
}
