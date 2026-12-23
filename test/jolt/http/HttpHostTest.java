package jolt.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import jolt.api.HttpRequest;
import jolt.api.HttpResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Serves real connections, one dispatch at a time, as the reload engine does. */
class HttpHostTest {
    private final BlockingQueue<String> log = new LinkedBlockingQueue<>();
    private final BlockingQueue<String> dispatched = new LinkedBlockingQueue<>();
    private final HttpClient client = HttpClient.newHttpClient();
    private volatile Throwable failure;
    private HttpHost host;
    private URI address;

    @BeforeEach
    void start() throws Exception {
        host = new HttpHost(0, this::dispatch, log::add);
        host.start();
        address = URI.create(log.take().replace("HTTP ready at ", ""));
    }

    @AfterEach
    void stop() {
        host.stop();
        client.close();
    }

    private synchronized HttpResponse<byte[]> dispatch(HttpRequest request) throws Throwable {
        dispatched.add(request.path());
        if (request.path().equals("/failure")) throw failure;
        return HttpResponse.text(200, request.path() + " " + request.bodyText());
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
        return client.send(java.net.http.HttpRequest.newBuilder(address.resolve(path))
                .timeout(Duration.ofSeconds(5)).build(), BodyHandlers.ofString());
    }
}
