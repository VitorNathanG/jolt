package jolt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Runs the development loop as its own process. */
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
            Runtime.getRuntime().addShutdownHook(new Thread(() -> { while (true) Thread.onSpinWait(); }));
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
            import jolt.api.*;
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
        Path log = directory.resolve("log.txt");
        Process process = start(root, log, "-javaagent:" + framework());
        try {
            await(log, process, "sources match the running application");
            Files.writeString(store, STORE.formatted("int edited = 1;"));
            await(log, process, "tier 2: changes in [state]");

            Files.writeString(store, STORE.formatted(FATAL));

            assertTrue(process.waitFor(20, TimeUnit.SECONDS), () -> "still running\n" + read(log));
            assertEquals(1, process.exitValue(), () -> read(log));
            assertTrue(read(log).contains("FATAL java.lang.OutOfMemoryError: fatal in constructor"), () -> read(log));
        } finally {
            process.destroyForcibly().waitFor();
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
        Path log = directory.resolve("log.txt");
        Process process = start(root, log);
        try (HttpClient client = HttpClient.newHttpClient()) {
            await(log, process, "sources match the running application");
            assertTrue(read(log).contains("tier-1 hot swap: UNAVAILABLE"), () -> read(log));
            assertEquals("first 1 1", get(client, log));

            Files.writeString(root.resolve("web/Web.java"), WEB.replace("first", "second"));

            await(log, process, "tier 2: changes in [web]");
            assertEquals("second 1 2", get(client, log));
        } finally {
            process.destroyForcibly().waitFor();
        }
    }

    /** The edited module only compiles against the output of its own process. */
    @Test
    void anotherLoopInTheSameDirectoryKeepsTheOutputs() throws Exception {
        Path root = directory.resolve("source");
        Files.createDirectories(root.resolve("state"));
        Files.createDirectories(root.resolve("web"));
        Files.writeString(root.resolve("state/Counter.java"), COUNTER);
        Files.writeString(root.resolve("web/Web.java"), WEB);
        Path other = directory.resolve("other");
        Files.createDirectories(other.resolve("state"));
        Files.writeString(other.resolve("state/Store.java"), STORE.formatted(""));
        Path log = directory.resolve("log.txt");
        Path otherLog = directory.resolve("other.txt");
        Process process = start(root, log);
        try {
            await(log, process, "sources match the running application");
            Process otherProcess = start(other, otherLog);
            try {
                await(otherLog, otherProcess, "sources match the running application");
                Files.writeString(root.resolve("web/Web.java"), WEB.replace("first", "second"));

                await(log, process, "profile: tier-2");
            } finally {
                otherProcess.destroyForcibly().waitFor();
            }
        } finally {
            process.destroyForcibly().waitFor();
        }
    }

    private Process start(Path root, Path log, String... options) throws Exception {
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.addAll(List.of(options));
        command.addAll(List.of("-cp", framework().toString(), "jolt.DevLoop", root.toString()));
        ProcessBuilder builder = new ProcessBuilder(command)
                .directory(directory.toFile()).redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().put("JOLT_HTTP_PORT", "0");
        return builder.start();
    }

    private static Path framework() throws URISyntaxException {
        return Path.of(DevLoop.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    private static String get(HttpClient client, Path log) throws Exception {
        String address = read(log).lines().filter(line -> line.contains("HTTP ready at ")).findFirst().orElseThrow()
                .replaceFirst(".*HTTP ready at ", "");
        HttpRequest request = HttpRequest.newBuilder(URI.create(address)).timeout(Duration.ofSeconds(20)).build();
        return client.send(request, BodyHandlers.ofString()).body();
    }

    private static void await(Path log, Process process, String text) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!read(log).contains(text)) {
            if (!process.isAlive() || System.nanoTime() > deadline) fail("no \"" + text + "\" in\n" + read(log));
            Thread.sleep(10);
        }
    }

    private static String read(Path log) {
        try {
            return Files.readString(log);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }
}
