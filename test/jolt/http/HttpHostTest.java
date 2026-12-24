package jolt.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.ConnectException;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import jolt.config.ConfigurationException;
import jolt.config.SettingSources;
import jolt.web.HttpRequest;
import jolt.web.HttpResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Serves real connections, one dispatch at a time, so that a body that is read during a dispatch delays the others. Only
 * the path /blocked waits for the test beside them.
 */
class HttpHostTest {
    private final BlockingQueue<String> log = new LinkedBlockingQueue<>();
    private final BlockingQueue<String> dispatched = new LinkedBlockingQueue<>();
    private final HttpClient client = HttpClient.newHttpClient();
    private final Semaphore blocked = new Semaphore(0);
    private final Semaphore proceed = new Semaphore(0);
    private volatile Throwable failure;
    private HttpHost host;
    private URI address;

    @BeforeEach
    void start() throws Exception {
        host = new HttpHost(settings(Map.of("jolt.http.port", " 0 ")), this::dispatch, log::add);
        host.start();
        address = URI.create(log.take().replace("HTTP ready at ", ""));
    }

    @AfterEach
    void stop() {
        host.stop(Duration.ZERO);
        client.close();
    }

    private static ListenerSettings settings(Map<String, String> properties) {
        return ListenerSettings.in(SettingSources.read(properties, Map.of(), Path.of("absent.properties")));
    }

    @Test
    void onlyThisMachineCanConnectByDefault() {
        assertEquals("127.0.0.1", host.address().getAddress().getHostAddress());
        assertEquals("127.0.0.1", address.getHost());
    }

    @Test
    void addressForAllInterfacesIsUsedAndReported() {
        HttpHost open = new HttpHost(settings(Map.of("jolt.http.port", "0", "jolt.http.address", "0.0.0.0")),
                this::dispatch, log::add);
        try {
            open.start();
            assertTrue(open.address().getAddress().isAnyLocalAddress());
            assertEquals(List.of("HTTP ready at http://0.0.0.0:" + open.address().getPort()), List.copyOf(log));
        } finally {
            open.stop(Duration.ZERO);
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "text  | 127.0.0.1 | jolt.http.port in property jolt.http.port is not a port from 0 to 65535",
            "-1    | 127.0.0.1 | jolt.http.port in property jolt.http.port is not a port from 0 to 65535",
            "65536 | ''        | jolt.http.port in property jolt.http.port is not a port from 0 to 65535",
            "0\uFFFD | ''     | jolt.http.port in property jolt.http.port contains a character that the JVM could not decode;"
                    + " use a UTF-8 locale or the file",
            "0     | ' '       | jolt.http.address in property jolt.http.address cannot be resolved"})
    void invalidSettingIsOneError(String port, String address, String reason) {
        ListenerSettings settings = settings(Map.of("jolt.http.port", port, "jolt.http.address", address));

        assertEquals(List.of("configuration error: " + reason), assertThrows(ConfigurationException.class,
                () -> new HttpHost(settings, this::dispatch, log::add)).lines());
    }

    @Test
    void addressIsDescribedWithItsSources() {
        assertEquals("[::1]:8080 (address from property jolt.http.address, port from its default)",
                settings(Map.of("jolt.http.address", " ::1 ")).description());
    }

    private HttpResponse<byte[]> dispatch(HttpRequest request) throws Throwable {
        if (!request.path().equals("/blocked")) return dispatchAlone(request);
        blocked.release();
        proceed.acquire();
        return HttpResponse.text(200, "done");
    }

    private synchronized HttpResponse<byte[]> dispatchAlone(HttpRequest request) throws Throwable {
        dispatched.add(request.path());
        if (request.path().equals("/failure")) throw failure;
        if (request.path().equals("/bytes")) return HttpResponse.status(303, request.body());
        if (request.path().equals("/query/all"))
            return HttpResponse.text(200, request.pathSegments() + " " + new TreeMap<>(request.query()));
        return HttpResponse.text(200, request.path() + " " + request.bodyText());
    }

    @Test
    void requestHasItsSegmentsAndAllQueryValuesInTheirOrder() throws Exception {
        assertEquals("[query/all] {a=[2, 1, 1], b=[, ], c d=[é=&]}", get("/query%2Fall?a=2&&b&a=1&c+d=%C3%A9=%26&b=&a=1&"));
    }

    @Test
    void onlyABodyHasATypeByDefault() throws Exception {
        assertEquals(List.of(), typesOf(""));
        assertEquals(List.of("application/octet-stream"), typesOf("a"));
    }

    private List<String> typesOf(String body) throws Exception {
        var request = java.net.http.HttpRequest.newBuilder(address.resolve("/bytes"))
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body)).build();
        java.net.http.HttpResponse<String> response = client.send(request, BodyHandlers.ofString());
        assertEquals("303 " + body, response.statusCode() + " " + response.body());
        return response.headers().allValues("Content-Type");
    }

    /** The server of the JDK takes the text after two slashes for the name of a host. */
    @ParameterizedTest
    @CsvSource({"//users/42?a=//b, //users/42", "///users/42, ///users/42", "http://localhost/users/42?a, /users/42"})
    void pathIsThatOfTheRequestTarget(String target, String path) throws Exception {
        try (Socket client = new Socket(address.getHost(), address.getPort())) {
            client.getOutputStream().write(("GET " + target + " HTTP/1.1\r\nHost: localhost\r\n\r\n")
                    .getBytes(StandardCharsets.UTF_8));

            assertEquals(path, dispatched.poll(10, TimeUnit.SECONDS));
        }
    }

    /** The class URI allows any text after the percent sign in the address of a host. */
    @Test
    void invalidPathIsAMistakeOfTheClient() throws Exception {
        try (Socket client = new Socket(address.getHost(), address.getPort())) {
            client.getOutputStream().write("GET //[fe80::1%zz]/x HTTP/1.1\r\nHost: localhost\r\n\r\n"
                    .getBytes(StandardCharsets.UTF_8));

            assertEquals("HTTP/1.1 400 Bad Request", reader(client).readLine());
        }
        assertEquals(List.of(), List.copyOf(log));
    }

    @Test
    void incompleteBodyDelaysOnlyItsOwnRequest() throws Exception {
        try (Socket stalled = sendPartialBody()) {
            assertEquals("/other ", get("/other"));

            stalled.getOutputStream().write("def".getBytes(StandardCharsets.UTF_8));

            BufferedReader response = reader(stalled);
            assertEquals("HTTP/1.1 200 OK", response.readLine());
            while (!response.readLine().isEmpty()) {}
            char[] body = new char["/stalled abcdef".length()];
            assertEquals(body.length, response.read(body));
            assertEquals("/stalled abcdef", new String(body));
        }
    }

    @Test
    void truncatedBodyIsNotDispatched() throws Exception {
        sendPartialBody().close();

        String failure = log.poll(10, TimeUnit.SECONDS);
        assertTrue(failure != null && failure.startsWith("HTTP request failed: java.io.IOException"), failure);
        assertEquals("/other ", get("/other"));
        assertEquals("[/other]", dispatched.toString());
    }

    @Test
    void disconnectedClientsDoNotDelayTheStop() throws Exception {
        sendPartialBody().close();
        assertTrue(log.poll(10, TimeUnit.SECONDS) != null);
        try (Socket client = new Socket(address.getHost(), address.getPort())) {
            client.getOutputStream().write("GET /blocked HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.UTF_8));
            assertTrue(blocked.tryAcquire(10, TimeUnit.SECONDS));
            // The connection is reset instead of closed, so the response cannot be written.
            client.setSoLinger(true, 0);
        }
        Thread.sleep(100);
        proceed.release();

        assertTrue(CompletableFuture.supplyAsync(() -> host.stop(Duration.ofSeconds(60))).get(10, TimeUnit.SECONDS));
    }

    /** The server of the JDK closes the connection a second after the stop, because it knows only whole seconds. */
    @Test
    void stopReportsARequestThatTakesTooLong() throws Exception {
        var request = client.sendAsync(request("/blocked"), BodyHandlers.ofString());
        assertTrue(blocked.tryAcquire(10, TimeUnit.SECONDS));
        long start = System.nanoTime();

        assertFalse(host.stop(Duration.ofMillis(100)));

        long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(millis >= 100 && millis < 1000, "the stop took " + millis + " ms");
        proceed.release();
        assertEquals("done", request.get(10, TimeUnit.SECONDS).body());
    }

    @Test
    void onlyRequestsThatRunAreFinishedDuringTheStop() throws Exception {
        try (Socket stalled = sendPartialBody()) {
            var running = client.sendAsync(request("/blocked"), BodyHandlers.ofString());
            assertTrue(blocked.tryAcquire(10, TimeUnit.SECONDS));
            CompletableFuture<Boolean> stop = CompletableFuture.supplyAsync(() -> host.stop(Duration.ofSeconds(20)));
            awaitRefusal();

            stalled.getOutputStream().write("def".getBytes(StandardCharsets.UTF_8));

            BufferedReader response = reader(stalled);
            assertEquals("HTTP/1.1 503 Service Unavailable", response.readLine());
            assertTrue(response.lines().takeWhile(line -> !line.isEmpty())
                    .anyMatch(line -> line.equalsIgnoreCase("Connection: close")));
            assertFalse(stop.isDone());
            proceed.release();
            assertTrue(stop.get(10, TimeUnit.SECONDS));
            assertEquals("done", running.get(10, TimeUnit.SECONDS).body());
            assertEquals("[]", dispatched.toString());
        }
    }

    /** A connection that the server has not accepted when its socket is closed can be reset instead of refused. */
    private void awaitRefusal() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (true) {
            assertTrue(System.nanoTime() < deadline, "the server does not refuse connections");
            try (Socket _ = new Socket(address.getHost(), address.getPort())) {
                Thread.sleep(5);
            } catch (ConnectException refused) {
                return;
            } catch (SocketException reset) {
                Thread.sleep(5);
            }
        }
    }

    static List<Arguments> failures() {
        return List.of(
                Arguments.of(new IllegalStateException("broken"), "java.lang.IllegalStateException: broken"),
                Arguments.of(new IOException("broken"), "java.io.IOException: broken"),
                Arguments.of(new AssertionError("broken"), "java.lang.AssertionError: broken"),
                Arguments.of(new StackOverflowError(), "java.lang.StackOverflowError"),
                Arguments.of(new OutOfMemoryError("broken"), "java.lang.OutOfMemoryError: broken"),
                Arguments.of(new Indescribable(), Indescribable.class.getName()));
    }

    @ParameterizedTest(name = "{1}")
    @MethodSource("failures")
    void failedRequestGetsAResponseAndIsLoggedOnce(Throwable failure, String description) throws Exception {
        this.failure = failure;

        java.net.http.HttpResponse<String> response = send("/failure");

        assertEquals(500, response.statusCode());
        assertEquals("internal server error\n", response.body());
        assertEquals("/other ", get("/other"));
        assertEquals(List.of("HTTP request failed: " + description), List.copyOf(log));
    }

    private static final class Indescribable extends RuntimeException {
        private static final long serialVersionUID = 1;

        @Override
        public String toString() { throw new IllegalStateException("no description"); }
    }

    /** Returns once the server is processing a request of which half the body is missing. */
    private Socket sendPartialBody() throws IOException {
        Socket socket = new Socket(address.getHost(), address.getPort());
        socket.setSoTimeout(10_000);
        socket.getOutputStream().write("""
                POST /stalled HTTP/1.1\r
                Host: localhost\r
                Content-Length: 6\r
                Expect: 100-continue\r
                \r
                abc""".getBytes(StandardCharsets.UTF_8));
        BufferedReader response = reader(socket);
        assertEquals("HTTP/1.1 100 Continue", response.readLine());
        while (!response.readLine().isEmpty()) {}
        return socket;
    }

    private static BufferedReader reader(Socket socket) throws IOException {
        return new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
    }

    private String get(String path) throws Exception { return send(path).body(); }

    private java.net.http.HttpResponse<String> send(String path) throws Exception {
        return client.send(request(path), BodyHandlers.ofString());
    }

    private java.net.http.HttpRequest request(String path) {
        return java.net.http.HttpRequest.newBuilder(address.resolve(path)).timeout(Duration.ofSeconds(5)).build();
    }
}
