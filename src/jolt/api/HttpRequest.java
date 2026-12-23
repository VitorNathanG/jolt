package jolt.api;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;

/** Immutable request metadata with a lazily buffered body. */
public final class HttpRequest {
    private final String method;
    private final String path;
    private final Map<String, String> query;
    private final HttpHeaders headers;
    private InputStream bodySource;
    private byte[] body;
    private UncheckedIOException bodyFailure;

    public HttpRequest(String method, String path, Map<String, String> query,
                       HttpHeaders headers, InputStream bodySource) {
        this.method = Objects.requireNonNull(method, "method");
        this.path = Objects.requireNonNull(path, "path");
        this.query = Map.copyOf(query);
        this.headers = Objects.requireNonNull(headers, "headers");
        this.bodySource = Objects.requireNonNull(bodySource, "bodySource");
    }

    public String method() { return method; }
    public String path() { return path; }
    public Map<String, String> query() { return query; }
    public HttpHeaders headers() { return headers; }

    public String query(String name, String fallback) { return query.getOrDefault(name, fallback); }

    public synchronized byte[] body() {
        if (body != null) return body.clone();
        if (bodyFailure != null) throw bodyFailure;
        InputStream source = bodySource;
        bodySource = null;
        byte[] loaded;
        try (source) {
            loaded = source.readAllBytes();
        } catch (IOException e) {
            bodyFailure = new UncheckedIOException(e);
            throw bodyFailure;
        }
        body = loaded;
        return body.clone();
    }

    public String bodyText() { return bodyText(StandardCharsets.UTF_8); }

    public String bodyText(Charset charset) { return new String(body(), charset); }
}
