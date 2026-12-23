package jolt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Runs the development loop as its own process, whose source root is a symbolic link. */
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

    @TempDir
    private Path directory;

    @Test
    void appliesEditsUnderALinkedRootAndEndsAfterAFatalError() throws Exception {
        Path store = directory.resolve("target/state/Store.java");
        Files.createDirectories(store.getParent());
        Files.writeString(store, STORE.formatted(""));
        Path root = Files.createSymbolicLink(directory.resolve("source"), directory.resolve("target"));
        Path log = directory.resolve("log.txt");
        Path framework = Path.of(DevLoop.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        ProcessBuilder command = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-javaagent:" + framework, "-cp", framework.toString(), "jolt.DevLoop", root.toString())
                .directory(directory.toFile()).redirectErrorStream(true).redirectOutput(log.toFile());
        command.environment().put("JOLT_HTTP_PORT", "0");
        Process process = command.start();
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
