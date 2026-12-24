package jolt.web;

import java.net.URLDecoder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Immutable request with its complete body. */
public final class HttpRequest {
    private final String method;
    private final List<String> pathSegments;
    private final Map<String, List<String>> query;
    private final HttpHeaders headers;
    private final byte[] body;

    /**
     * Gets the path as the client sent it, with its percent-encoding. Fails if it does not begin with a slash or has an
     * invalid percent sequence.
     */
    public HttpRequest(String method, String path, Map<String, List<String>> query,
                       HttpHeaders headers, byte[] body) {
        this.method = Objects.requireNonNull(method, "method");
        if (!path.startsWith("/")) throw new IllegalArgumentException("the path of a request must begin with /");
        this.pathSegments = Stream.of(path.substring(1).split("/", -1)).map(HttpRequest::decode).toList();
        this.query = query.entrySet().stream()
                .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, values -> List.copyOf(values.getValue())));
        this.headers = Objects.requireNonNull(headers, "headers");
        this.body = body.clone();
    }

    public String method() { return method; }
    /** The decoded path, in which a slash can also come from an encoded one within a segment. */
    public String path() { return "/" + String.join("/", pathSegments); }
    /** The decoded texts between the slashes of the path. The last one is empty if the path ends with a slash. */
    public List<String> pathSegments() { return pathSegments; }
    /** All values of each name, in the order of the request. The value of a name without = is empty. */
    public Map<String, List<String>> query() { return query; }
    public HttpHeaders headers() { return headers; }

    /** The first value of the name, which can be empty, or the fallback if the name has no values. */
    public String query(String name, String fallback) {
        List<String> values = query.getOrDefault(name, List.of());
        return values.isEmpty() ? fallback : values.getFirst();
    }

    /** A plus is a space only in a query. */
    private static String decode(String segment) {
        return URLDecoder.decode(segment.replace("+", "%2B"), StandardCharsets.UTF_8);
    }

    public byte[] body() { return body.clone(); }

    public String bodyText() { return bodyText(StandardCharsets.UTF_8); }

    public String bodyText(Charset charset) { return new String(body(), charset); }
}
