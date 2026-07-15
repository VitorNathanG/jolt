package jolt;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jolt.api.HttpRequest;
import jolt.api.HttpResponse;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Function;

/** Stable HTTP transport adapter around the reloadable application dispatcher. */
final class HttpHost {
    private final HttpServer server;
    private final Function<HttpRequest, HttpResponse> dispatcher;
    private final Consumer<String> log;

    HttpHost(int port, Function<HttpRequest, HttpResponse> dispatcher, Consumer<String> log) throws IOException {
        this.dispatcher = dispatcher;
        this.log = log;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/", this::handle);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    }

    void start() {
        server.start();
        log.accept("HTTP ready at http://127.0.0.1:" + server.getAddress().getPort());
    }

    private void handle(HttpExchange exchange) throws IOException {
        HttpResponse response;
        try {
            response = dispatcher.apply(toRequest(exchange));
        } catch (Exception e) {
            log.accept("HTTP request failed: " + e);
            response = HttpResponse.text(500, "internal server error\n");
        }
        write(exchange, response);
    }

    private static HttpRequest toRequest(HttpExchange exchange) throws IOException {
        return new HttpRequest(
                exchange.getRequestMethod(),
                exchange.getRequestURI().getPath(),
                parseQuery(exchange.getRequestURI().getRawQuery()),
                new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
    }

    private static void write(HttpExchange exchange, HttpResponse response) throws IOException {
        byte[] body = response.body();
        exchange.getResponseHeaders().set("Content-Type", response.contentType());
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("X-Powered-By", "jolt");
        boolean head = exchange.getRequestMethod().equalsIgnoreCase("HEAD");
        exchange.sendResponseHeaders(response.status(), head ? -1 : body.length);
        if (!head) exchange.getResponseBody().write(body);
        exchange.close();
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) return Map.of();
        Map<String, String> query = new LinkedHashMap<>();
        for (String pair : rawQuery.split("&")) {
            String[] parts = pair.split("=", 2);
            String name = URLDecoder.decode(parts[0], StandardCharsets.UTF_8);
            String value = parts.length == 1 ? "" : URLDecoder.decode(parts[1], StandardCharsets.UTF_8);
            query.put(name, value);
        }
        return Map.copyOf(query);
    }
}
