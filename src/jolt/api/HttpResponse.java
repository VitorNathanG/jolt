package jolt.api;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

/** Immutable fluent response returned by reloadable application code. */
public final class HttpResponse<T> {
    private final int status;
    private final HttpHeaders headers;
    private final T body;

    public HttpResponse(int status, HttpHeaders headers, T body) {
        if (status < 100 || status > 599) throw new IllegalArgumentException("invalid HTTP status: " + status);
        this.status = status;
        this.headers = Objects.requireNonNull(headers, "headers");
        this.body = copyBytes(body);
    }

    public static <T> HttpResponse<T> ok(T body) { return new HttpResponse<>(200, HttpHeaders.empty(), body); }

    public static <T> HttpResponse<T> status(int status, T body) {
        return new HttpResponse<>(status, HttpHeaders.empty(), body);
    }

    public static HttpResponse<byte[]> bytes(int status, String contentType, byte[] body) {
        return HttpResponse.status(status, body).header("Content-Type", contentType);
    }

    public static HttpResponse<byte[]> text(int status, String body) {
        return bytes(status, "text/plain; charset=utf-8", body.getBytes(StandardCharsets.UTF_8));
    }

    public static HttpResponse<byte[]> json(String body) {
        return bytes(200, "application/json; charset=utf-8", body.getBytes(StandardCharsets.UTF_8));
    }

    public static HttpResponse<byte[]> html(String body) {
        return bytes(200, "text/html; charset=utf-8", body.getBytes(StandardCharsets.UTF_8));
    }

    public int status() { return status; }
    public HttpHeaders headers() { return headers; }
    public T body() { return copyBytes(body); }

    public HttpResponse<T> status(int status) { return new HttpResponse<>(status, headers, body); }

    public HttpResponse<T> header(String name, String value) {
        return new HttpResponse<>(status, headers.set(name, value), body);
    }

    public HttpResponse<T> addHeader(String name, String value) {
        return new HttpResponse<>(status, headers.add(name, value), body);
    }

    public <U> HttpResponse<U> body(U body) { return new HttpResponse<>(status, headers, body); }

    @SuppressWarnings("unchecked")
    private static <T> T copyBytes(T value) {
        return value instanceof byte[] bytes ? (T) bytes.clone() : value;
    }
}
