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
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Ends applications during a request, their start, or the closing of their objects. */
@Execution(ExecutionMode.CONCURRENT)
class ProcessEndTest {
    private static final int TERMINATED = 143;
    private static final Map<String, String> ANY_PORT = Map.of("JOLT_HTTP_PORT", "0");
    /** With these, Jolt ends a process after 1.9 seconds if its output blocks, and with the default limits after 9.5. */
    private static final Map<String, String> SHORT_LIMITS =
            Map.of("JOLT_HTTP_PORT", "0", "JOLT_END_REQUESTS", "PT0.3S", "JOLT_END_CLOSING", "PT0.4S");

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

    private JavaProcess startWithShortLimits(boolean release, Map<String, String> sources) throws Exception {
        return JavaProcess.startApplication(directory, release, sources, SHORT_LIMITS);
    }

    private static long millisSince(long start) { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start); }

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

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void endIsNotDelayedBeyondItsLimits(boolean release) throws Exception {
        String store = STORE.formatted("Thread.sleep(60_000);");
        try (HttpClient client = HttpClient.newHttpClient();
             JavaProcess process = startWithShortLimits(release, Map.of("state/Store.java", store, "web/Web.java", WEB))) {
            process.await("HTTP ready at ");
            client.sendAsync(process.request("/wait").timeout(Duration.ofSeconds(60)).build(), BodyHandlers.ofString());
            process.await("the request waits");
            long start = System.nanoTime();

            process.terminate();

            assertEquals(TERMINATED, process.status(), process::log);
            long millis = millisSince(start);
            assertTrue(millis >= 700 && millis < 4000, "the end took " + millis + " ms");
            assertEquals(List.of("[jolt] ERROR requests take longer than 0.3 seconds",
                    "[jolt] ERROR the process ends before closing is complete: state.Store is still closing, not closed yet: []"),
                    (release ? process.errors().lines() : process.output().lines().filter(line -> line.contains(" ERROR "))).toList(),
                    process::log);
        }
    }

    /** A terminal or pipe that nobody reads has the same effect as this stream. */
    @Test
    void blockedOutputDoesNotKeepTheProcessAlive() throws Exception {
        try (JavaProcess process = startWithShortLimits(true, Map.of("state/Store.java", """
                package state;
                import java.io.*;
                import java.util.concurrent.locks.LockSupport;
                @jolt.api.Service public class Store implements AutoCloseable {
                    public Store() {
                        System.setErr(new PrintStream(OutputStream.nullOutputStream()) {
                            @Override public void println(String line) { while (true) LockSupport.park(); }
                        });
                    }
                    public void close() { System.out.println("closed"); }
                }
                """))) {
            process.await("closed");
            long start = System.nanoTime();

            assertEquals(0, process.status(), process::log);
            long millis = millisSince(start);
            assertTrue(millis < 4000, "the end took " + millis + " ms");
            assertEquals("closed\n", process.output());
        }
    }

    /** The start holds a lock while it writes this line. */
    @Test
    void outputThatBlocksTheStartDoesNotKeepTheProcessAlive() throws Exception {
        try (JavaProcess process = startWithShortLimits(true, Map.of("web/Web.java", """
                package web;
                import java.io.*;
                import java.util.concurrent.locks.LockSupport;
                import jolt.web.*;
                @Controller public class Web {
                    public Web() {
                        PrintStream output = System.out;
                        System.setOut(new PrintStream(OutputStream.nullOutputStream()) {
                            @Override public void println(String line) {
                                output.println(line);
                                while (line.contains("HTTP ready at ")) LockSupport.park();
                            }
                        });
                    }
                    @Get("/") public HttpResponse<byte[]> get() { return HttpResponse.text(200, "served"); }
                }
                """))) {
            process.await("HTTP ready at ");
            long start = System.nanoTime();

            process.terminate();

            assertEquals(TERMINATED, process.status(), process::log);
            long millis = millisSince(start);
            assertTrue(millis < 4000, "the end took " + millis + " ms");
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
                            @jolt.api.Provides public static ExecutorService executor() { return Executors.newCachedThreadPool(); }
                        }
                        """,
                "state/A.java", """
                        package state;
                        @jolt.api.Service public class A implements AutoCloseable {
                            public A() { new Thread(() -> { while (true) java.util.concurrent.locks.LockSupport.park(); }).start(); }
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
