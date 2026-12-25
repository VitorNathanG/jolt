package jolt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

/** Runs the command that tests an application in its own process. */
@Execution(ExecutionMode.CONCURRENT)
class TestsCommandTest {
    @TempDir
    private Path directory;

    @BeforeEach
    void createApplication() throws IOException {
        write("source/shop/Limits.java",
                "package shop; @jolt.api.Config(\"shop\") public record Limits(@jolt.api.Default(\"3\") int items) {}");
        write("tests/shop/LimitsTest.java", """
                package shop;
                class LimitsTest {
                    private final Limits limits;
                    LimitsTest(Limits limits) { this.limits = limits; }
                    @jolt.test.Test void defaultCounts() {
                        System.out.println("items " + limits.items());
                        jolt.test.Checks.assertEquals(3, limits.items());
                    }
                }
                """);
    }

    private void write(String file, String text) throws IOException {
        Path path = directory.resolve(file);
        Files.createDirectories(path.getParent());
        Files.writeString(path, text);
    }

    private JavaProcess start(String... arguments) throws Exception { return start(Map.of("SHOP_ITEMS", "8"), arguments); }

    private JavaProcess start(Map<String, String> environment, String... arguments) throws Exception {
        return start(JavaProcess.framework(), environment, arguments);
    }

    private JavaProcess start(Path framework, Map<String, String> environment, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("-cp", framework.toString(), "jolt.Tests"));
        command.addAll(List.of(arguments));
        return JavaProcess.start(directory, environment, command);
    }

    @Test
    void optionsAreUsedButNotTheEnvironment() throws Exception {
        write("application.properties", "shop.items=7");
        try (JavaProcess tests = start("source", "tests")) {
            assertEquals(0, tests.status(), tests::log);
            assertEquals("shop  1 passed\n", tests.output());
        }
        try (JavaProcess tests = start("source", "tests"); JavaProcess all = start("--all", "source", "tests")) {
            assertEquals(0, tests.status(), tests::log);
            assertEquals(0, all.status(), all::log);
            assertEquals("shop  1 unchanged\n", tests.output());
            assertEquals("shop  1 passed\n", all.output());
        }
        write("tests/application.properties", "shop.items=6");
        try (JavaProcess tests = start("--jobs=1", "--silence=20", "source", "tests", "shop/LimitsTest.defaultCounts")) {
            assertEquals(1, tests.status());
            assertTrue(tests.output().contains("expected 3 but was 6\n"), tests::log);
        }
    }

    @Test
    void outputsOfARunWithMoreModulesOfTheJdkAreNotUsed() throws Exception {
        try (JavaProcess more = start(Map.of("JDK_JAVA_OPTIONS", "--add-modules=jdk.incubator.vector"), "source", "tests")) {
            assertEquals(0, more.status(), more::log);
        }
        try (JavaProcess tests = start("source", "tests")) {
            assertEquals(0, tests.status(), tests::log);
            assertEquals("shop  1 passed\n", tests.output());
        }
    }

    @Test
    void allowedSilenceCanBeChosen() throws Exception {
        write("tests/shop/LimitsTest.java",
                "package shop; class LimitsTest { @jolt.test.Test void waits() throws Exception { Thread.sleep(60_000); } }");
        try (JavaProcess tests = start("--silence=1", "source", "tests")) {
            assertEquals(1, tests.status());
            assertTrue(tests.output().contains("nothing was reported for 1 seconds, so the process was ended"), tests::log);
        }
    }

    @Test
    void wrongArgumentsAreErrors() throws Exception {
        for (List<String> arguments : List.of(List.of("source"), List.of("--other", "source", "tests"), List.of("--jobs=0", "source", "tests"),
                List.of("--silence=x", "source", "tests")))
            try (JavaProcess tests = start(arguments.toArray(String[]::new))) {
                assertEquals(1, tests.status());
                assertTrue(tests.errors().contains("usage: jolt.Tests "), tests::log);
            }
        Map<List<String>, String> problems = Map.of(List.of("missing", "tests"), "missing",
                List.of("source", "missing"), "there is no directory with tests: ",
                List.of("source", "source"), "the tests must not be in the source root or around it: ");
        for (Map.Entry<List<String>, String> problem : problems.entrySet())
            try (JavaProcess tests = start(problem.getKey().toArray(String[]::new))) {
                assertEquals(1, tests.status());
                assertTrue(tests.errors().contains(problem.getValue()) && tests.errors().lines().count() == 1, tests::log);
            }
    }

    /**
     * The first run holds the state while its test waits. The second one sees an edit from this time, and finds neither the
     * earlier pass nor one of the interrupted run. It does not need its JAR any more.
     */
    @Test
    void secondRunWaitsAndInterruptedRunStoresNothing() throws Exception {
        write("tests/shop/LimitsTest.java", """
                package shop;
                import java.nio.file.*;
                class LimitsTest {
                    @jolt.test.Test void waits() throws Exception {
                        if (!Files.exists(Path.of("hold"))) return;
                        Files.writeString(Path.of("started"), String.valueOf(ProcessHandle.current().pid()));
                        Thread.sleep(60_000);
                    }
                }
                """);
        try (JavaProcess earlier = start("source", "tests")) {
            assertEquals(0, earlier.status(), earlier::log);
        }
        write("hold", "");
        Path started = directory.resolve("started");
        try (JavaProcess first = start("--all", "source", "tests")) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (!Files.exists(started) || Files.size(started) == 0) {
                assertTrue(System.nanoTime() < deadline, first::log);
                Thread.sleep(10);
            }
            Path framework = Files.copy(JavaProcess.framework(), directory.resolve("jolt.jar"));
            try (JavaProcess second = start(framework, Map.of(), "source", "tests")) {
                second.await("waiting for another run of the tests");
                Files.delete(framework);
                Files.delete(directory.resolve("hold"));
                write("source/added/Part.java", "package added; class Part {}");
                write("tests/added/PartTest.java", "package added; class PartTest { @jolt.test.Test void passes() {} }");
                first.terminate();
                first.status();
                assertEquals(0, second.status(), second::log);
                assertEquals("added  1 passed\nshop   1 passed\n", second.output());
            }
            long process = Long.parseLong(Files.readString(started));
            assertTrue(ProcessHandle.of(process).stream().noneMatch(ProcessHandle::isAlive));
        }
        try (Stream<Path> files = Files.walk(directory.resolve("work"))) {
            assertTrue(files.noneMatch(file -> file.endsWith("staging")));
        }
    }
}
