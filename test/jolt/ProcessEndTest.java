package jolt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.ConnectException;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Ends applications during a request, their start, or the closing of their objects. */
class ProcessEndTest {
    private static final int TERMINATED = 143;
    private static final Map<String, String> ANY_PORT = Map.of("JOLT_HTTP_PORT", "0");

    private static final String STORE = """
            package state;
            @jolt.api.Service public class Store implements AutoCloseable {
                public volatile boolean closed;
                public void close() throws Exception { closed = true; %s }
            }
            """;

    /** The request ends when the file exists. */
    private static final String WEB = """
            package web;
            import java.nio.file.*;
            import jolt.web.*;
            @Controller public class Web implements AutoCloseable {
                private final state.Store store;
                public Web(state.Store store) { this.store = store; }
                public void close() {}
                @Get("/wait") public HttpResponse<byte[]> await() throws InterruptedException {
                    System.out.println("the request waits");
                    while (Files.notExists(Path.of("continue"))) Thread.sleep(5);
                    return HttpResponse.text(200, "closed: " + store.closed);
                }
            }
            """;

    @TempDir
    private Path directory;

    private JavaProcess start(boolean release, Map<String, String> sources) throws Exception {
        return JavaProcess.startApplication(directory, release, sources, ANY_PORT);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void objectsAreClosedAfterTheRunningRequest(boolean release) throws Exception {
        // The process ends before the client, which waits for its requests.
        try (HttpClient client = HttpClient.newHttpClient();
             JavaProcess process = start(release, Map.of("state/Store.java", STORE.formatted(""), "web/Web.java", WEB))) {
            process.await("HTTP ready at ");
            var request = process.request("/wait").build();
            var response = client.sendAsync(request, BodyHandlers.ofString());
            process.await("the request waits");

            process.terminate();
            awaitRefusal(request.uri());
            Thread.sleep(200);
            assertFalse(process.log().contains("closed"), process::log);
            Files.createFile(directory.resolve("continue"));

            assertEquals("closed: false", response.get(10, TimeUnit.SECONDS).body());
            assertEquals(TERMINATED, process.status(), process::log);
            assertEquals(List.of("[jolt] closed: [web.Web, state.Store]"), (release ? process.errors() : process.output())
                    .lines().filter(line -> line.contains("closed")).toList(), process::log);
        }
    }

    /** A connection that the server has not accepted when its socket is closed can be reset instead of refused. */
    private static void awaitRefusal(URI address) throws IOException, InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (true) {
            assertTrue(System.nanoTime() < deadline, "the process does not refuse connections");
            try (Socket _ = new Socket(address.getHost(), address.getPort())) {
                Thread.sleep(5);
            } catch (ConnectException refused) {
                return;
            } catch (SocketException reset) {
                Thread.sleep(5);
            }
        }
    }

    @Test
    void endIsNotDelayedBeyondItsLimits() throws Exception {
        String store = STORE.formatted("Thread.sleep(60_000);");
        try (HttpClient client = HttpClient.newHttpClient();
             JavaProcess process = start(true, Map.of("state/Store.java", store, "web/Web.java", WEB))) {
            process.await("HTTP ready at ");
            client.sendAsync(process.request("/wait").timeout(Duration.ofSeconds(60)).build(), BodyHandlers.ofString());
            process.await("the request waits");
            long start = System.nanoTime();

            process.terminate();

            assertEquals(TERMINATED, process.status(), process::log);
            long seconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start);
            assertTrue(seconds < 12, "the end took " + seconds + " seconds");
            assertEquals("""
                    [jolt] ERROR requests take longer than 5 seconds
                    [jolt] ERROR the process ends before closing is complete: state.Store is still closing, not closed yet: []
                    """, process.errors());
        }
    }

    /** A terminal or pipe that nobody reads has the same effect as this stream. */
    @Test
    void blockedOutputDoesNotKeepTheProcessAlive() throws Exception {
        try (JavaProcess process = start(true, Map.of("state/Store.java", """
                package state;
                import java.io.*;
                @jolt.api.Service public class Store implements AutoCloseable {
                    public Store() {
                        System.setErr(new PrintStream(OutputStream.nullOutputStream()) {
                            @Override public void println(String line) { while (true) Thread.onSpinWait(); }
                        });
                    }
                    public void close() { System.out.println("closed"); }
                }
                """))) {
            assertEquals(0, process.status(), process::log);
            assertEquals("closed\n", process.output());
        }
    }

    @Test
    void fatalErrorDuringTheClosingEndsTheProcess() throws Exception {
        String store = STORE.formatted("if (closed) throw new OutOfMemoryError(\"fatal\");");
        try (JavaProcess process = start(true, Map.of("state/Store.java", store))) {
            assertEquals(1, process.status(), process::log);
            assertEquals("[jolt] FATAL closing state.Store: java.lang.OutOfMemoryError\n", process.errors());
        }
    }

    /** The first object keeps the process alive until the constructor of the second one has reached its end. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"fails | throw new IllegalStateException(\"late\");", "returns | ;"})
    void endDuringTheStartOfAReleaseClosesWhatWasCreated(String constructor, String end) throws Exception {
        try (JavaProcess process = start(true, Map.of(
                "state/A.java", """
                        package state;
                        import java.util.concurrent.CountDownLatch;
                        @jolt.api.Service public class A implements AutoCloseable {
                            final CountDownLatch proceed = new CountDownLatch(1);
                            final CountDownLatch reached = new CountDownLatch(1);
                            public void close() throws Exception {
                                proceed.countDown();
                                reached.await();
                                Thread.sleep(300);
                            }
                        }
                        """,
                "state/B.java", """
                        package state;
                        @jolt.api.Service public class B implements AutoCloseable {
                            public B(A a) throws Exception {
                                System.out.println("the constructor waits");
                                a.proceed.await();
                                a.reached.countDown();
                                %s
                            }
                            public void close() {}
                        }
                        """.formatted(end),
                "state/C.java", """
                        package state;
                        @jolt.api.Service public class C {
                            public C(B b) { System.out.println("created C"); }
                        }
                        """))) {
            process.await("the constructor waits");

            process.terminate();

            assertEquals(TERMINATED, process.status(), process::log);
            assertEquals("the constructor waits\n", process.output());
            assertEquals("[jolt] closed: [state.A]\n", process.errors());
        }
    }

    /** An ordinary end would wait for the thread. */
    @Test
    void failedStartInDevelopmentClosesWhatWasCreated() throws Exception {
        try (JavaProcess process = start(false, Map.of(
                "state/Resources.java", """
                        package state;
                        import java.util.concurrent.*;
                        public class Resources {
                            @jolt.api.Kept public static ExecutorService executor() { return Executors.newCachedThreadPool(); }
                        }
                        """,
                "state/A.java", """
                        package state;
                        @jolt.api.Service public class A implements AutoCloseable {
                            public A() { new Thread(() -> { while (true) Thread.onSpinWait(); }).start(); }
                            public void close() {}
                        }
                        """,
                "state/B.java", """
                        package state;
                        @jolt.api.Service public class B {
                            public B(A a) { throw new IllegalStateException("broken start"); }
                        }
                        """))) {
            assertEquals(1, process.status(), process::log);
            assertTrue(process.log().contains("java.lang.IllegalStateException: broken start"), process::log);
            assertTrue(process.output().endsWith("[jolt] closed: [state.A, state.Resources#executor]\n"), process::log);
        }
    }
}
