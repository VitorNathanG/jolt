package jolt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Runs the development loop as its own process. */
@Execution(ExecutionMode.CONCURRENT)
class DevLoopTest {
    private static final String STORE = """
            package state;
            @jolt.api.Service
            public final class Store {
                public Store() { %s }
            }
            """;

    /** An ordinary exit would wait for the hook, and old code would keep serving. */
    private static final String FATAL = """
            Runtime.getRuntime().addShutdownHook(new Thread(() -> { while (true) java.util.concurrent.locks.LockSupport.park(); }));
            if (true) throw new OutOfMemoryError("fatal in constructor");
            """;

    private static final String COUNTER = """
            package state;
            @jolt.api.Service
            public final class Counter {
                private int count;
                public int next() { return ++count; }
            }
            """;

    private static final String WEB = """
            package web;
            import jolt.web.*;
            import state.Counter;
            @Controller
            public final class Web {
                private final Counter counter;
                private int count;
                public Web(Counter counter) { this.counter = counter; }
                @Get("/") public HttpResponse<byte[]> index() {
                    return HttpResponse.text(200, "first " + ++count + " " + counter.next());
                }
            }
            """;

    @TempDir
    private Path directory;

    @Test
    void appliesEditsUnderALinkedRootAndEndsAfterAFatalError() throws Exception {
        Path store = directory.resolve("target/state/Store.java");
        Files.createDirectories(store.getParent());
        Files.writeString(store, STORE.formatted(""));
        Path root = Files.createSymbolicLink(directory.resolve("source"), directory.resolve("target"));
        try (JavaProcess process = start(root, "-javaagent:" + JavaProcess.framework())) {
            process.await("sources match the running application");
            Files.writeString(store, STORE.formatted("int edited = 1;"));
            process.await("tier 2: changes in [state]");

            Files.writeString(store, STORE.formatted(FATAL));

            assertEquals(1, process.status(), process::log);
            assertTrue(process.log().contains("FATAL java.lang.OutOfMemoryError: fatal in constructor"), process::log);
        }
    }

    /** The work directory of the loop is then in the source root, with the source that Jolt generates. */
    @Test
    void loopCanRunInItsSourceRoot() throws Exception {
        Path store = directory.resolve("state/Store.java");
        Files.createDirectories(store.getParent());
        Files.writeString(store, STORE.formatted(""));
        try (JavaProcess process = run(List.of(), List.of("."))) {
            process.await("sources match the running application");

            Files.writeString(store, STORE.formatted("int edited = 1;"));

            process.await("tier 2: changes in [state]");
        }
    }

    @Test
    void fatalErrorDuringTheStartEndsTheProcessWithoutClosing() throws Exception {
        Path root = directory.resolve("source");
        Files.createDirectories(root.resolve("state"));
        Files.writeString(root.resolve("state/First.java"), """
                package state;
                @jolt.api.Service public final class First implements AutoCloseable { public void close() {} }
                """);
        Files.writeString(root.resolve("state/Store.java"),
                STORE.formatted(FATAL).replace("public Store()", "public Store(First first)"));
        try (JavaProcess process = start(root)) {
            assertEquals(1, process.status(), process::log);
            assertTrue(process.log().contains("java.lang.OutOfMemoryError: fatal in constructor"), process::log);
            assertFalse(process.log().contains("closed"), process::log);
        }
    }

    /** The edited module restarts its counter and the lower module continues. */
    @Test
    void methodChangeWithoutTheAgentRecreatesTheModule() throws Exception {
        Path root = directory.resolve("source");
        Files.createDirectories(root.resolve("state"));
        Files.createDirectories(root.resolve("web"));
        Files.writeString(root.resolve("state/Counter.java"), COUNTER);
        Files.writeString(root.resolve("web/Web.java"), WEB);
        try (JavaProcess process = start(root); HttpClient client = HttpClient.newHttpClient()) {
            process.await("sources match the running application");
            assertTrue(process.log().contains("tier-1 hot swap: UNAVAILABLE"), process::log);
            assertFalse(process.log().contains("ignored links"), process::log);
            assertFalse(process.log().contains("no modules"), process::log);
            assertEquals("first 1 1", process.get(client, "/"));

            Files.writeString(root.resolve("web/Web.java"), WEB.replace("first", "second"));

            process.await("tier 2: changes in [web]");
            assertEquals("second 1 2", process.get(client, "/"));
        }
    }

    /** The first request waits in the old version until a later one, on the new version, opens the latch. */
    @Test
    void waitingRequestDelaysNeitherAReloadNorAnotherRequest() throws Exception {
        String web = """
                package web;
                import java.util.concurrent.TimeUnit;
                import jolt.web.*;
                @Controller
                public final class Web {
                    private final state.Latch latch;
                    public Web(state.Latch latch) { this.latch = latch; }
                    @Get("/wait") public HttpResponse<byte[]> await() throws InterruptedException {
                        System.out.println("the request waits");
                        return HttpResponse.text(200, "first " + latch.await(60, TimeUnit.SECONDS));
                    }
                    @Get("/open") public HttpResponse<byte[]> open() {
                        latch.countDown();
                        return HttpResponse.text(200, "first opened");
                    }
                }
                """;
        Path root = directory.resolve("source");
        Files.createDirectories(root.resolve("state"));
        Files.createDirectories(root.resolve("web"));
        Files.writeString(root.resolve("state/Latch.java"), """
                package state;
                @jolt.api.Service
                public final class Latch extends java.util.concurrent.CountDownLatch {
                    public Latch() { super(1); }
                }
                """);
        Files.writeString(root.resolve("web/Web.java"), web);
        // The process ends before the client, which waits for its requests.
        try (HttpClient client = HttpClient.newHttpClient(); JavaProcess process = start(root)) {
            process.await("sources match the running application");
            CompletableFuture<HttpResponse<String>> waiting = client.sendAsync(
                    process.request("/wait").timeout(Duration.ofSeconds(90)).build(), BodyHandlers.ofString());
            process.await("the request waits");

            Files.writeString(root.resolve("web/Web.java"), web.replace("first", "second"));

            process.await("tier 2: changes in [web]");
            assertFalse(waiting.isDone(), process::log);
            assertEquals("second opened", process.get(client, "/open"));
            assertEquals("first true", waiting.get(20, TimeUnit.SECONDS).body());
        }
    }

    /** The edited module only compiles against the output of its own process. */
    @Test
    void anotherLoopInTheSameDirectoryDeletesOnlyTheOutputsOfEndedOnes() throws Exception {
        Path root = directory.resolve("source");
        Files.createDirectories(root.resolve("state"));
        Files.createDirectories(root.resolve("web"));
        Files.writeString(root.resolve("state/Counter.java"), COUNTER);
        Files.writeString(root.resolve("web/Web.java"), WEB);
        Path other = directory.resolve("other");
        Files.createDirectories(other.resolve("state"));
        Files.writeString(other.resolve("state/Store.java"), STORE.formatted(""));
        List<Path> foreign = List.of(directory.resolve("work/tmp/app/Main.java"), directory.resolve("work/tmp/run-app/Main.java"),
                directory.resolve("work/out/app/Main.java"));
        for (Path file : foreign) {
            Files.createDirectories(file.getParent());
            Files.writeString(file, "");
        }
        try (JavaProcess process = start(root)) {
            process.await("sources match the running application");
            try (JavaProcess otherProcess = start(other)) {
                otherProcess.await("sources match the running application");
                Files.writeString(root.resolve("web/Web.java"), WEB.replace("first", "second"));

                process.await("profile: tier-2");
                assertEquals(1 + 2, entriesIn("work/out"));
                assertEquals(2 + 2, entriesIn("work/tmp"));
            }
        }
        try (JavaProcess process = start(other)) {
            process.await("sources match the running application");
            assertEquals(1 + 1, entriesIn("work/out"));
            assertEquals(2 + 1, entriesIn("work/tmp"));
            for (Path file : foreign) assertTrue(Files.exists(file), file::toString);
        }
    }

    private long entriesIn(String path) throws IOException {
        try (Stream<Path> entries = Files.list(directory.resolve(path))) {
            return entries.count();
        }
    }

    static Stream<Arguments> invalidArguments() {
        return Stream.of(
                Arguments.of(List.of(), "usage: jolt.DevLoop <source root>"),
                Arguments.of(List.of(""), "usage: jolt.DevLoop <source root>"),
                Arguments.of(List.of("source", "source"), "usage: jolt.DevLoop <source root>"),
                Arguments.of(List.of("missing"), "source root not found: /.*/missing"),
                Arguments.of(List.of("dangling"), "source root not found: /.*/dangling"),
                Arguments.of(List.of("file"), "source root is not a directory: /.*/file"));
    }

    @ParameterizedTest
    @MethodSource("invalidArguments")
    void invalidRootEndsTheProcessBeforeItCreatesDirectories(List<String> arguments, String message) throws Exception {
        Files.createDirectory(directory.resolve("source"));
        Files.createFile(directory.resolve("file"));
        Files.createSymbolicLink(directory.resolve("dangling"), directory.resolve("nothing"));
        try (JavaProcess process = run(List.of(), arguments)) {
            assertEquals(1, process.status(), process::log);
            assertTrue(Pattern.compile(message + "$", Pattern.MULTILINE).matcher(process.log()).find(), process::log);
            assertFalse(Files.exists(directory.resolve("work")));
        }
    }

    @Test
    void firstModuleCanBeAddedToAnEmptyRoot() throws Exception {
        Path root = Files.createDirectory(directory.resolve("source"));
        try (JavaProcess process = start(root); HttpClient client = HttpClient.newHttpClient()) {
            process.await("sources match the running application");
            assertTrue(process.log().contains("no modules in " + root.toRealPath()
                    + " — each directory with Java files is a module"), process::log);

            Files.createDirectory(root.resolve("web"));
            Files.writeString(root.resolve("web/Web.java"), """
                    package web;
                    import jolt.web.*;
                    @Controller
                    public final class Web {
                        @Get("/") public HttpResponse<byte[]> get() { return HttpResponse.text(200, "added"); }
                    }
                    """);

            process.await("tier 2: changes in [web]");
            assertEquals("added", process.get(client, "/"));
        }
    }

    @Test
    void linkedModuleIsNamedWhenItsImporterDoesNotCompile() throws Exception {
        Path root = directory.resolve("source");
        Files.createDirectories(root.resolve("web"));
        Files.writeString(root.resolve("web/Page.java"), "package web;\nimport mail.Mail;\nclass Page { Mail mail; }");
        Files.createDirectory(directory.resolve("shared"));
        Files.writeString(directory.resolve("shared/Mail.java"), "package mail; public class Mail {}");
        Files.createSymbolicLink(root.resolve("mail"), directory.resolve("shared"));
        Files.createSymbolicLink(root.resolve("file"), directory.resolve("shared/Mail.java"));
        try (JavaProcess process = start(root)) {
            assertEquals(1, process.status(), process::log);
            assertTrue(process.log().contains("ignored links to directories: [mail] — a module must be a directory itself"),
                    process::log);
            assertTrue(process.log().contains("initial application compilation failed"), process::log);
        }
    }

    private JavaProcess start(Path root, String... options) throws Exception {
        return run(List.of(options), List.of(root.toString()));
    }

    private JavaProcess run(List<String> options, List<String> arguments) throws Exception {
        List<String> command = new ArrayList<>(options);
        command.addAll(List.of("-cp", JavaProcess.framework().toString(), "jolt.DevLoop"));
        command.addAll(arguments);
        return JavaProcess.start(directory, "0", command);
    }
}
