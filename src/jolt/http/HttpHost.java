package jolt.http;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jolt.config.ConfigurationException;
import jolt.web.HttpHeaders;
import jolt.web.HttpRequest;
import jolt.web.HttpResponse;

import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** HTTP transport adapter around the dispatcher of an application. */
public final class HttpHost {
    /** Answers one request with an encoded response. */
    @FunctionalInterface
    public interface Dispatcher {
        HttpResponse<byte[]> dispatch(HttpRequest request) throws Throwable;
    }

    private final HttpServer server;
    private final Dispatcher dispatcher;
    private final Consumer<String> log;
    /** Requests from the time when their body is complete until their response is written. */
    private int running;
    private boolean stopping;

    /** Fails with a {@link ConfigurationException} if it cannot listen as the settings say. */
    public HttpHost(ListenerSettings settings, Dispatcher dispatcher, Consumer<String> log) {
        this.dispatcher = dispatcher;
        this.log = log;
        server = listen(settings);
        server.createContext("/", this::handle);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    }

    private static HttpServer listen(ListenerSettings settings) {
        InetSocketAddress address = settings.toSocketAddress();
        try {
            return HttpServer.create(address, 0);
        } catch (IOException e) {
            throw new ConfigurationException("cannot listen on " + settings.description() + ": " + e.getMessage());
        }
    }

    public void start() {
        server.start();
        log.accept("HTTP ready at http://" + hostIn(address().getAddress()) + ":" + address().getPort());
    }

    InetSocketAddress address() { return server.getAddress(); }

    /** The JDK reports the IPv6 address for all interfaces, also if it was given the other one. */
    private static String hostIn(InetAddress address) {
        if (address.isAnyLocalAddress()) return "0.0.0.0";
        return address instanceof Inet6Address ? "[" + address.getHostAddress() + "]" : address.getHostAddress();
    }

    /**
     * Refuses new connections, and answers new requests on open ones with 503. Returns whether all running requests have
     * ended, for which it waits at most for the limit. Open connections can stay open until the
     * limit, rounded up to whole seconds.
     */
    public boolean stop(Duration limit) {
        synchronized (this) { stopping = true; }
        // Rounded up, because the server closes the connections of running requests after its limit.
        int seconds = Math.toIntExact(limit.plusNanos(999_999_999).toSeconds());
        // The server waits for its whole limit after a client that disconnected before its response was complete.
        Thread.ofPlatform().daemon().name("jolt-http-stop").start(() -> server.stop(seconds));
        return awaitRequests(System.nanoTime() + limit.toNanos());
    }

    /** An interruption does not shorten the wait. */
    private synchronized boolean awaitRequests(long deadline) {
        boolean interrupted = false;
        for (long left = deadline - System.nanoTime(); running > 0 && left > 0; left = deadline - System.nanoTime()) {
            try {
                TimeUnit.NANOSECONDS.timedWait(this, left);
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
        return running == 0;
    }

    private void handle(HttpExchange exchange) throws IOException {
        HttpRequest request;
        try {
            request = toRequest(exchange);
        } catch (IllegalArgumentException e) {
            write(exchange, HttpResponse.text(400, "bad request\n"));
            return;
        } catch (Throwable e) {
            write(exchange, failed(e));
            return;
        }
        if (!begin()) {
            write(exchange, HttpResponse.text(503, "the server is stopping\n").header("Connection", "close"));
            return;
        }
        try {
            write(exchange, answer(request));
        } finally {
            finish();
        }
    }

    private synchronized boolean begin() {
        if (stopping) return false;
        running++;
        return true;
    }

    private synchronized void finish() {
        running--;
        notifyAll();
    }

    private HttpResponse<byte[]> answer(HttpRequest request) {
        try {
            return dispatcher.dispatch(request);
        } catch (Throwable e) {
            return failed(e);
        }
    }

    private HttpResponse<byte[]> failed(Throwable failure) {
        log.accept("HTTP request failed: " + describe(failure));
        return HttpResponse.text(500, "internal server error\n");
    }

    /** Application exceptions can fail to describe themselves. */
    private static String describe(Throwable failure) {
        try {
            return failure.toString();
        } catch (Throwable broken) {
            return failure.getClass().getName();
        }
    }

    /**
     * Reads the whole body first, so that a slow client does not keep a version of the application in use. Fails with an
     * IllegalArgumentException if the path is not valid.
     */
    private static HttpRequest toRequest(HttpExchange exchange) throws IOException {
        return new HttpRequest(
                exchange.getRequestMethod(),
                pathOf(exchange.getRequestURI()),
                parseQuery(exchange.getRequestURI().getRawQuery()),
                HttpHeaders.copyOf(exchange.getRequestHeaders()),
                exchange.getRequestBody().readAllBytes());
    }

    /** The path as the client sent it. A URI takes the text after two slashes for the name of a host. */
    private static String pathOf(URI target) {
        return target.isAbsolute() ? target.getRawPath() : target.toString().split("[?#]", 2)[0];
    }

    private static void write(HttpExchange exchange, HttpResponse<byte[]> response) throws IOException {
        try {
            byte[] body = response.body();
            if (body == null) throw new IllegalStateException("raw HTTP response body must not be null");
            response.headers().asMap().forEach((name, values) ->
                    exchange.getResponseHeaders().put(name, new ArrayList<>(values)));
            if (body.length > 0 && !exchange.getResponseHeaders().containsKey("Content-Type"))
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

    private static Map<String, List<String>> parseQuery(String rawQuery) {
        if (rawQuery == null) return Map.of();
        Map<String, List<String>> query = new HashMap<>();
        for (String pair : rawQuery.split("&")) {
            if (pair.isEmpty()) continue;
            String[] parts = pair.split("=", 2);
            String name = URLDecoder.decode(parts[0], java.nio.charset.StandardCharsets.UTF_8);
            String value = parts.length == 1 ? "" : URLDecoder.decode(parts[1], java.nio.charset.StandardCharsets.UTF_8);
            query.computeIfAbsent(name, _ -> new ArrayList<>()).add(value);
        }
        return query;
    }
}
