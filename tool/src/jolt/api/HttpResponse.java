package jolt.api;

import java.nio.charset.StandardCharsets;

/** Response returned by reloadable application code to Jolt's stable HTTP host. */
public record HttpResponse(int status, String contentType, byte[] body) {
    public HttpResponse {
        body = body.clone();
    }

    public static HttpResponse text(int status, String body) {
        return new HttpResponse(status, "text/plain; charset=utf-8", body.getBytes(StandardCharsets.UTF_8));
    }

    public static HttpResponse json(String body) {
        return new HttpResponse(200, "application/json; charset=utf-8", body.getBytes(StandardCharsets.UTF_8));
    }

    public static HttpResponse html(String body) {
        return new HttpResponse(200, "text/html; charset=utf-8", body.getBytes(StandardCharsets.UTF_8));
    }
}
