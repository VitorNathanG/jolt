package jolt.testing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;
import jolt.library.Libraries;
import jolt.library.LibraryBuilder;
import jolt.source.ModuleFiles;
import jolt.test.Selection;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

/** What is compiled and run again after a change. The modules are state, greeting and web, and each uses the one before. */
@Execution(ExecutionMode.CONCURRENT)
class IncrementalTestsTest {
    private static final List<String> UNCHANGED = List.of("state 1 unchanged", "greeting 1 unchanged", "web 1 unchanged");

    @TempDir
    private Path directory;
    private TestedApplication application;

    @BeforeEach
    void createModules() throws Exception {
        application = new TestedApplication(directory)
                .module("state/Store.java", "package state; @jolt.api.Service public class Store { public int count() { return 1; } }")
                .module("state/Port.java", "package state; public interface Port { int value(); }")
                .module("greeting/Greeter.java", """
                        package greeting;
                        @jolt.api.Service public class Greeter {
                            private final state.Store store;
                            public Greeter(state.Store store) { this.store = store; }
                            public int count() { return store.count(); }
                        }
                        """)
                .module("web/Page.java", """
                        package web;
                        @jolt.api.Service public class Page {
                            private final greeting.Greeter greeter;
                            public Page(greeting.Greeter greeter) { this.greeter = greeter; }
                            public int count() { return greeter.count(); }
                        }
                        """)
                .test("state/StoreTest.java", test("state", "Store", "StoreTest", 1))
                .test("greeting/GreeterTest.java", test("greeting", "Greeter", "GreeterTest", 1))
                .test("web/PageTest.java", test("web", "Page", "PageTest", 1));
    }

    private static String test(String module, String service, String name, int count) {
        return """
                package %s;
                class %s {
                    private final %s tested;
                    %2$s(%3$s tested) { this.tested = tested; }
                    @Test void counts() { Trace.add("%1$s"); assertEquals(%d, tested.count()); }
                }
                """.formatted(module, name, service, count);
    }

    private void changeStore(int count) throws IOException {
        application.module("state/Store.java",
                "package state; @jolt.api.Service public class Store { public int count() { return " + count + "; } }");
    }

    private void assertRan(String... modules) throws IOException {
        assertEquals(List.of(modules).stream().sorted().toList(), application.trace().stream().sorted().toList());
    }

    @Test
    void secondRunCompilesAndRunsNothing() throws Exception {
        assertEquals(List.of("state 1 passed", "greeting 1 passed", "web 1 passed"), application.run().requirePassed().counts());
        assertRan("greeting", "state", "web");

        TestedApplication.Run second = application.run().requirePassed();

        assertEquals(UNCHANGED, second.counts());
        assertEquals(List.of(settingsNote()), second.notes());
        assertRan();
        assertEquals(List.of("state 1 passed", "greeting 1 passed", "web 1 passed"), application.runAll().requirePassed().counts());
        assertRan("greeting", "state", "web");
    }

    @Test
    void changedBodyCompilesOneModuleAndRunsTheTestsOfAllThatUseIt() throws Exception {
        application.run().requirePassed();
        application.trace();
        application.module("state/Store.java", "package state; @jolt.api.Service public class Store { public int count() {"
                + " return Integer.valueOf(1); } }");
        TestedApplication.Run run = application.run().requirePassed();
        assertEquals(List.of("compiled state"), run.compilations());
        assertRan("greeting", "state", "web");
    }

    @Test
    void changedDeclarationCompilesTheModulesThatUseIt() throws Exception {
        application.run().requirePassed();
        application.module("state/Store.java", "package state; @jolt.api.Service public class Store { public int count() { return 1; }"
                + " public long count(int other) { return 2; } }");
        assertTrue(application.run().requirePassed().compilations().containsAll(List.of("compiled state", "compiled greeting",
                "compiled web", "compiled the tests of state", "compiled the tests of greeting", "compiled the tests of web")));
    }

    @Test
    void changedTestRunsOnlyItsModule() throws Exception {
        application.run().requirePassed();
        application.trace();
        application.test("web/PageTest.java", test("web", "Page", "PageTest", 1).replace("counts", "renamed"));
        TestedApplication.Run run = application.run().requirePassed();
        assertEquals(List.of("compiled the tests of web", "compiled the generated source for web"), run.compilations());
        assertEquals(List.of("state 1 unchanged", "greeting 1 unchanged", "web 1 passed"), run.counts());
        assertRan("web");
    }

    /** The module greeting receives the object as an interface of state, and does not name the module web. */
    @Test
    void changedImplementationInAnUnrelatedModuleRunsTheTests() throws Exception {
        application.module("greeting/Greeter.java", """
                package greeting;
                @jolt.api.Service public class Greeter {
                    private final state.Port port;
                    public Greeter(state.Port port) { this.port = port; }
                    public int count() { return port.value(); }
                }
                """).module("other/Impl.java", "package other; @jolt.api.Service public class Impl implements state.Port { public int value() { return 1; } }");
        application.run().requirePassed();
        application.trace();
        application.module("other/Impl.java", "package other; @jolt.api.Service public class Impl implements state.Port { public int value() { return 2; } }");
        TestedApplication.Run run = application.run().requireFailed("  GreeterTest.counts\n    expected 1 but was 2");
        assertEquals(List.of("compiled other"), run.compilations());
        assertRan("greeting", "web");
    }

    @Test
    void changedSettingsAndCaseFilesRunTheTestsAgain() throws Exception {
        application.testFile("web/numbers.json", "[1]").test("web/PageTest.java", """
                package web;
                class PageTest { @Test @JsonCases("numbers.json") void isOne(int number) { assertEquals(1, number); } }
                """);
        application.run().requirePassed();
        application.trace();
        application.testFile("application-test.properties", "a.b=c");
        assertEquals(List.of("state 1 passed", "greeting 1 passed", "web 1 passed"), application.run().counts());
        application.testFile("web/numbers.json", "[1, 2]");
        assertEquals(List.of("state 1 unchanged", "greeting 1 unchanged", "web 1 passed, 1 failed"), application.run().counts());
        Files.delete(application.source.resolve("application-test.properties"));
        application.testFile("web/numbers.json", "[1]");
        assertEquals(List.of("state 1 passed", "greeting 1 passed", "web 1 passed"), application.run().counts());
    }

    /** The module greeting receives the object that reads the file as an interface of state, and does not name the module other. */
    @Test
    void changedResourceFileRunsTheTestsOfAllThatUseItsModule() throws Exception {
        application.module("greeting/Greeter.java", """
                package greeting;
                @jolt.api.Service public class Greeter {
                    private final state.Port port;
                    public Greeter(state.Port port) { this.port = port; }
                    public int count() { return port.value(); }
                }
                """).module("other/Impl.java", """
                package other;
                @jolt.api.Service public class Impl implements state.Port {
                    public int value() {
                        try (var content = Impl.class.getResourceAsStream("count.txt")) {
                            return Integer.parseInt(new String(content.readAllBytes()));
                        } catch (java.io.IOException e) {
                            throw new java.io.UncheckedIOException(e);
                        }
                    }
                }
                """).module("loose/Loose.java", "package loose; class Loose {}")
                .test("loose/LooseTest.java", """
                        package loose;
                        class LooseTest { @Test void unrelatedFileIsMissing() { assertTrue(Loose.class.getResource("/other/count.txt") == null); } }
                        """)
                .resource("other", "other/count.txt", "1");
        assertTrue(application.run().requirePassed().counts().contains("loose 1 passed"));

        application.resource("other", "other/count.txt", "2");
        TestedApplication.Run run = application.run().requireFailed("  GreeterTest.counts\n    expected 1 but was 2");

        assertEquals(List.of(), run.compilations());
        assertEquals(List.of("loose 1 unchanged", "state 1 unchanged"),
                run.counts().stream().filter(line -> !line.contains("failed")).sorted().toList());
        application.resource("other", "other/count.txt", "1");
        application.run().requirePassed();
    }

    /** Otherwise the new content would be stored as the result for the old one. */
    @Test
    void resourceFileThatChangesDuringTheRunIsAnError() throws Exception {
        application.resource("state", "state/text.txt", "old").test("state/StoreTest.java", """
                package state;
                class StoreTest {
                    @Test void hasTheText() throws java.io.IOException {
                        try (var content = Store.class.getResourceAsStream("text.txt")) { assertEquals("old", new String(content.readAllBytes())); }
                    }
                }
                """);
        application.onNote = note -> {
            if (!note.equals("compiled state")) return;
            try {
                application.resource("state", "state/text.txt", "new");
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        };
        application.run().requireFailed(ModuleFiles.resource(application.source, "state", "state/text.txt") + " changed after it was read");

        application.onNote = _ -> {};
        application.resource("state", "state/text.txt", "old");
        application.run().requirePassed();
    }

    @Test
    void caseFileWithTheNameOfAResourceFileIsAnError() throws Exception {
        application.testFile("web/numbers.json", "[1]").resource("state", "web/numbers.json", "[2]").test("web/PageTest.java", """
                package web;
                class PageTest { @Test @JsonCases("numbers.json") void isOne(int number) { assertEquals(1, number); } }
                """);

        application.run().requireFailed(application.testPath("web/numbers.json") + ": has the name of the resource file "
                + ModuleFiles.resource(application.source, "state", "web/numbers.json"));
    }

    @Test
    void changedLibraryRunsTheTestsAgain() throws Exception {
        Path neighbor = null;
        for (int value = 1; value <= 2; value++) {
            LibraryBuilder.Library library = new LibraryBuilder(directory, "numbers")
                    .source("numbers/Number.java", "package numbers; public class Number { public static int get() { return " + value + "; } }")
                    .withClassPath("neighbor.jar").install(Files.createTempDirectory(directory, "libraries"));
            neighbor = library.jar().resolveSibling("neighbor.jar");
            Files.copy(new LibraryBuilder(directory, "neighbor").source("beside/Class.java", "package beside; public class Class {}")
                    .install(Files.createTempDirectory(directory, "neighbors")).jar(), neighbor);
            application.use(new Libraries(application.source.resolve("libraries.txt"), library.line(),
                    List.of(new Libraries.Library(library.jar(), library.checksum())), Set.of("numbers")));
            application.test("web/PageTest.java",
                    """
                            package web;
                            class PageTest {
                                @Test void usesTheLibrary() { assertEquals(1, numbers.Number.get()); }
                                @Test void fileBesideItIsNotVisible() {
                                    assertThrows(ClassNotFoundException.class, () -> Class.forName("beside.Class"));
                                }
                            }
                            """);
            TestedApplication.Run run = application.run();
            if (value == 1) run.requirePassed();
            else assertEquals("web 1 passed, 1 failed", run.requireFailed("expected 1 but was 2").counts().getLast());
        }
        assertTrue(Files.exists(neighbor));
    }

    @Test
    void classWithEveryRunRunsItsModuleEveryTime() throws Exception {
        String extension = " class Watching%s { public void around(TestInfo test, TestCall call) throws Throwable { call.run(); } }";
        String test = "class PageTest { @Test void a() { Trace.add(\"web\"); } }";
        for (String source : List.of("@EveryRun abstract class Watching {}\n" + test.replace("PageTest", "PageTest extends Watching"),
                "@EveryRun" + extension.formatted(" implements TestExtension") + "\n@With(Watching.class) " + test,
                "@EveryRun abstract class Base implements TestExtension {}" + extension.formatted(" extends Base")
                        + "\n@With(Watching.class) " + test)) {
            application.test("web/PageTest.java", "package web;\n" + source);
            application.run().requirePassed();
            application.trace();
            assertEquals(List.of("state 1 unchanged", "greeting 1 unchanged", "web 1 passed"), application.run().requirePassed().counts());
            assertRan("web");
        }
    }

    /** The test depends on a file that Jolt does not know. */
    @Test
    void failureWithTheSameContentReplacesAnEarlierPass() throws Exception {
        Path marker = Files.createFile(directory.resolve("marker"));
        application.test("web/PageTest.java", "package web;\nclass PageTest { @Test void a() { assertTrue(java.nio.file.Files.exists("
                + "java.nio.file.Path.of(\"" + marker + "\"))); } }");
        application.run().requirePassed();
        Files.delete(marker);
        assertEquals(UNCHANGED, application.run().requirePassed().counts());
        application.runAll().requireFailed();
        assertEquals(List.of("state 1 unchanged", "greeting 1 unchanged", "web 0 passed, 1 failed"), application.run().counts());
    }

    @Test
    void selectionAlwaysRunsAndPassesOnlyAWholeModule() throws Exception {
        application.test("web/PageTest.java", """
                package web;
                class PageTest {
                    @Test void good() { Trace.add("good"); }
                    @Test @Case("1") void good(int number) { Trace.add("overload"); }
                    @Test void bad() { Trace.add("bad"); assertTrue(false); }
                    @Test void goodToo() { Trace.add("goodToo"); }
                }
                """);
        assertEquals(List.of("web 2 passed"), application.run("web/PageTest.good").requirePassed().counts());
        assertRan("good", "overload");
        assertEquals(List.of("web 3 passed"), application.run("web/PageTest.good", "web/PageTest.goodToo").requirePassed().counts());
        assertRan("good", "goodToo", "overload");
        assertEquals(List.of("state 1 passed", "greeting 1 passed", "web 3 passed, 1 failed"), application.run().requireFailed().counts());
        application.trace();
        assertEquals(List.of("state 1 passed"), application.run("state").requirePassed().counts());
        assertRan("state");
        assertEquals("state 1 unchanged", application.run().counts().getFirst());
        application.run("state/StoreTest").requirePassed();
        assertEquals("state 1 passed", application.run().counts().getFirst());
    }

    @Test
    void undoneCompilationErrorCompilesAndRunsNothing() throws Exception {
        application.run().requirePassed();
        String text = Files.readString(application.testPath("web/PageTest.java"));
        application.testFile("web/PageTest.java", text.replace("tested.count()", "tested.cuont()"));
        application.run().requireFailed("cannot find symbol");
        application.testFile("web/PageTest.java", text);
        TestedApplication.Run run = application.run().requirePassed();
        assertEquals(UNCHANGED, run.counts());
        assertEquals(List.of(settingsNote()), run.notes());

        String page = Files.readString(ModuleFiles.source(application.source, "web/Page.java"));
        application.module("web/Page.java", "package web; class Page { broken }");
        application.run().requireFailed();
        application.module("web/Page.java", page);
        run = application.run().requirePassed();
        assertEquals(UNCHANGED, run.counts());
        assertEquals(List.of(settingsNote()), run.notes());
    }

    @Test
    void damagedAndLeftOverStateIsComputedAgain() throws Exception {
        application.run().requirePassed();
        for (Path file : filesIn(application.state(), "Store.class")) Files.writeString(file, "damaged");
        assertEquals(List.of("compiled state"), application.run().requirePassed().compilations());
        byte[] noText = {(byte) 0xff, (byte) 0xfe, '\n'};
        for (Path file : filesIn(application.state(), "digests")) Files.write(file, noText);
        assertEquals(UNCHANGED, application.run().requirePassed().counts());
        Path passes = filesIn(application.state(), "passes").getFirst();
        try (Stream<Path> files = Files.list(passes)) {
            for (Path file : files.toList()) Files.write(file, noText);
        }
        assertEquals(List.of("state 1 passed", "greeting 1 passed", "web 1 passed"), application.run().requirePassed().counts());
        for (Path file : filesIn(application.state(), "Page.class")) Files.delete(file);
        Path place = filesIn(application.state(), "lock").getFirst().getParent();
        Files.createDirectories(place.resolve("staging/left"));
        Files.writeString(place.resolve("staging/left/x"), "x");
        TestedApplication.Run run = application.run().requirePassed();
        assertEquals(List.of("compiled web"), run.compilations());
        assertEquals(UNCHANGED, run.counts());
    }

    @Test
    void unusedOutputsAreDeletedAfterACompleteRun() throws Exception {
        application.run().requirePassed();
        int before = filesIn(application.state(), "digests").size();
        changeStore(5);
        application.run().requireFailed();
        assertEquals(before, filesIn(application.state(), "digests").size());
        for (String file : List.of("PageTest.java", "Trace.java")) Files.delete(application.testPath("web/" + file));
        application.run();
        assertTrue(filesIn(application.state(), "digests").size() < before);
        assertEquals(List.of(), filesIn(application.state(), "PageTest.class"));
    }

    private String settingsNote() {
        return "settings of the tests: " + application.source.resolve("application-test.properties") + " (absent)";
    }

    private static List<Path> filesIn(Path directory, String name) throws IOException {
        try (Stream<Path> files = Files.walk(directory)) {
            return files.filter(file -> file.getFileName().toString().equals(name)).toList();
        }
    }

    @Test
    void removedAndAddedModulesDoNotDisturbTheOthers() throws Exception {
        application.run().requirePassed();
        application.module("extra/Part.java", "package extra; @jolt.api.Service public class Part { public int count() { return 1; } }")
                .test("extra/PartTest.java", test("extra", "Part", "PartTest", 1));
        TestedApplication.Run run = application.run().requirePassed();
        assertEquals(List.of("extra 1 passed", "state 1 unchanged", "greeting 1 unchanged", "web 1 unchanged"),
                run.counts().stream().sorted(Comparator.comparing(line -> !line.startsWith("extra"))).toList());

        for (String file : List.of("PartTest.java", "Trace.java")) Files.delete(application.testPath("extra/" + file));
        Files.delete(ModuleFiles.source(application.source, "extra/Part.java"));
        assertEquals(UNCHANGED, application.run().requirePassed().counts());
    }

    /** The expected results are those of this list, and of runs that have no stored state. */
    @Test
    void seriesOfEditsGivesTheResultsOfCompleteRuns() throws Exception {
        record Step(int count, int stateExpects, int webExpects, List<String> failed) {}
        for (Step step : List.of(new Step(1, 1, 1, List.of()), new Step(2, 1, 1, List.of("StoreTest", "GreeterTest", "PageTest")),
                new Step(2, 2, 1, List.of("GreeterTest", "PageTest")), new Step(2, 2, 2, List.of("GreeterTest")),
                new Step(1, 2, 2, List.of("StoreTest", "PageTest")), new Step(3, 3, 3, List.of("GreeterTest")), new Step(1, 1, 1, List.of()))) {
            changeStore(step.count());
            application.test("state/StoreTest.java", test("state", "Store", "StoreTest", step.stateExpects()));
            application.test("web/PageTest.java", test("web", "Page", "PageTest", step.webExpects()));
            application.test("web/CasesTest.java", """
                    package web;
                    class CasesTest {
                        private final Page page;
                        CasesTest(Page page) { this.page = page; }
                        @Test @Case("1") @Case("2") void isAtLeast(int count) { assertTrue(page.count() >= count); }
                    }
                    """);
            TestedApplication.Run incremental = application.run();
            assertEquals(step.failed().stream().map(name -> "  " + name + ".counts").toList(), incremental.report().stream()
                    .filter(line -> line.endsWith(".counts")).toList(), incremental::text);
            assertEquals(step.count() == 1, incremental.report().contains("  CasesTest.isAtLeast(2)"), incremental::text);
            assertFalse(incremental.report().contains("  CasesTest.isAtLeast(1)"), incremental::text);
            TestedApplication.assertSameResults(application.runWithoutState(), incremental);
        }
    }

    /** The test waits for the files, but only while there is a file with the name together. */
    private String meeting(String module, String name, String... files) {
        return """
                package %s;
                import java.nio.file.*;
                class %s {
                    private static final Path DIRECTORY = Path.of("%s");
                    @Test void meets() throws Exception {
                        Trace.add("start");
                        Files.writeString(DIRECTORY.resolve("%1$s.started"), "");
                        for (String file : List.of("%s"))
                            for (int wait = 0; wait < 2_000 && Files.exists(DIRECTORY.resolve("together")); wait++) {
                                if (Files.exists(DIRECTORY.resolve(file))) break;
                                Thread.sleep(10);
                            }
                        // Tests of parallel processes overlap in this time.
                        if (!Files.exists(DIRECTORY.resolve("together"))) Thread.sleep(300);
                        Trace.add("end");
                        Files.writeString(DIRECTORY.resolve("%1$s.ended"), "");
                    }
                }
                """.formatted(module, name, directory, String.join("\", \"", files));
    }

    /** The first module ends last, but is the first in the report. */
    @Test
    void modulesRunAtTheSameTimeOrOneAfterAnother() throws Exception {
        Path together = Files.createFile(directory.resolve("together"));
        application.test("state/StoreTest.java", meeting("state", "StoreTest", "web.started", "web.ended"))
                .test("web/PageTest.java", meeting("web", "PageTest", "state.started"));
        Files.delete(application.testPath("greeting/GreeterTest.java"));
        Files.delete(application.testPath("greeting/Trace.java"));
        TestedApplication.Run parallel = application.run(new TestOptions(true, 2, TestOptions.DEFAULT.silence(), new Selection(List.of())));
        assertEquals(List.of("start", "start", "end", "end"), application.trace());
        Files.delete(together);
        TestedApplication.Run separate = application.run(new TestOptions(true, 1, TestOptions.DEFAULT.silence(), new Selection(List.of())));
        assertEquals(List.of("start", "end", "start", "end"), application.trace());
        assertEquals(parallel.report(), separate.report());
    }

    /** A build of Jolt with the same content has other dates in its JAR. */
    @Test
    void changedJoltRunsTheTestsAgain() throws Exception {
        application.run().requirePassed();
        application.useFramework(frameworkWith("again.jar", ""));
        assertEquals(UNCHANGED, application.run().requirePassed().counts());
        application.useFramework(frameworkWith("changed.jar", "changed"));
        assertEquals(List.of("state 1 passed", "greeting 1 passed", "web 1 passed"), application.run().requirePassed().counts());
    }

    /** Copies the JAR of Jolt with the current time for all entries, and adds one if its text is not empty. */
    private Path frameworkWith(String name, String text) throws Exception {
        Path copy = directory.resolve(name);
        try (JarFile jar = new JarFile(TestedApplication.framework().toFile());
             JarOutputStream output = new JarOutputStream(Files.newOutputStream(copy))) {
            for (JarEntry entry : jar.stream().toList()) {
                output.putNextEntry(new JarEntry(entry.getName()));
                jar.getInputStream(entry).transferTo(output);
            }
            if (!text.isEmpty()) {
                output.putNextEntry(new JarEntry("added.txt"));
                output.write(text.getBytes(StandardCharsets.UTF_8));
            }
        }
        return copy;
    }

    /** Otherwise a dependency that Jolt missed would hide that a pass is old. */
    @Test
    void testProcessHasOnlyTheModulesThatCount() throws Exception {
        application.test("state/StoreTest.java", """
                package state;
                class StoreTest {
                    @Test void otherModuleIsMissing() { assertThrows(ClassNotFoundException.class, () -> Class.forName("web.Page")); }
                }
                """);
        application.run("state").requirePassed();
    }
}
