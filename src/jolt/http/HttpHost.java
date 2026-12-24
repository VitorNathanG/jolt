package jolt.http;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jolt.web.HttpHeaders;
import jolt.web.HttpRequest;
import jolt.web.HttpResponse;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/** Stable HTTP transport adapter around the reloadable application dispatcher. */
public final class HttpHost {
    /** Answers one request with an encoded response. */
    @FunctionalInterface
    public interface Dispatcher {
        HttpResponse<byte[]> dispatch(HttpRequest request) throws Throwable;
    }

    private final HttpServer server;
    private final Dispatcher dispatcher;
    private final Consumer<String> log;

    public HttpHost(int port, Dispatcher dispatcher, Consumer<String> log) throws IOException {
        this.dispatcher = dispatcher;
        this.log = log;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/", this::handle);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    }

    /** The port in the environment variable {@code JOLT_HTTP_PORT}, or 8080 without it. */
    public static int configuredPort() {
        String configured = System.getenv().getOrDefault("JOLT_HTTP_PORT", "8080");
        try {
            return Integer.parseInt(configured);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("invalid JOLT_HTTP_PORT: " + configured, e);
        }
    }

    public void start() {
        server.start();
        log.accept("HTTP ready at http://127.0.0.1:" + server.getAddress().getPort());
    }

    void stop() { server.stop(0); }

    private void handle(HttpExchange exchange) throws IOException {
        HttpResponse<byte[]> response;
        try {
            response = dispatcher.dispatch(toRequest(exchange));
        } catch (Throwable e) {
            log.accept("HTTP request failed: " + describe(e));
            response = HttpResponse.text(500, "internal server error\n");
        }
        write(exchange, response);
    }

    /** Application exceptions can fail to describe themselves. */
    private static String describe(Throwable failure) {
        try {
            return failure.toString();
        } catch (Throwable broken) {
            return failure.getClass().getName();
        }
    }

    /** Reads the whole body first, because the dispatcher may make other requests wait. */
    private static HttpRequest toRequest(HttpExchange exchange) throws IOException {
        return new HttpRequest(
                exchange.getRequestMethod(),
                exchange.getRequestURI().getPath(),
                parseQuery(exchange.getRequestURI().getRawQuery()),
                HttpHeaders.copyOf(exchange.getRequestHeaders()),
                exchange.getRequestBody().readAllBytes());
    }

    private static void write(HttpExchange exchange, HttpResponse<byte[]> response) throws IOException {
        try {
            byte[] body = response.body();
            if (body == null) throw new IllegalStateException("raw HTTP response body must not be null");
            response.headers().asMap().forEach((name, values) ->
                    exchange.getResponseHeaders().put(name, new ArrayList<>(values)));
            if (!exchange.getResponseHeaders().containsKey("Content-Type"))
                exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
            if (!exchange.getResponseHeaders().containsKey("Cache-Control"))
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
            if (!exchange.getResponseHeaders().containsKey("X-Powered-By"))
                exchange.getResponseHeaders().set("X-Powered-By", "jolt");
            int status = response.status();
            boolean noBody = exchange.getRequestMethod().equalsIgnoreCase("HEAD")
                    || status < 200 || status == 204 || status == 205 || status == 304;
            exchange.sendResponseHeaders(status, noBody ? -1 : body.length);
            if (!noBody) exchange.getResponseBody().write(body);
        } finally {
            exchange.close();
        }
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) return Map.of();
        Map<String, String> query = new LinkedHashMap<>();
        for (String pair : rawQuery.split("&")) {
            String[] parts = pair.split("=", 2);
            String name = URLDecoder.decode(parts[0], java.nio.charset.StandardCharsets.UTF_8);
            String value = parts.length == 1 ? "" : URLDecoder.decode(parts[1], java.nio.charset.StandardCharsets.UTF_8);
            query.put(name, value);
        }
        return Map.copyOf(query);
    }
}
