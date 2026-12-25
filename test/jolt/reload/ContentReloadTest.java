package jolt.reload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import jolt.config.SettingSources;
import jolt.library.LibraryBuilder;
import jolt.lifecycle.EndLimits;
import jolt.source.ModuleFiles;
import jolt.web.HttpHeaders;
import jolt.web.HttpRequest;
import jolt.web.HttpResponse;
import jolt.web.runtime.Router;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Reloads after changes on disk; a counter that continues shows that its object survived. */
class ContentReloadTest {
    private static final String STATE = """
            package state;
            @jolt.api.Service
            public final class State {
                private int count;
                public int next() { return ++count; }
            }
            """;

    private static final String GREETING = """
            package greeting;
            import state.State;
            @jolt.api.Service
            public final class Greeting {
                private final State state;
                private int count;
                public Greeting(State state) { this.state = state; }
                public String text() { return "hello " + state.next() + " " + ++count; }
            }
            """;

    private static final String WEB = """
            package web;
            import greeting.Greeting;
            import jolt.web.HttpResponse;
            @jolt.web.Controller
            public final class Web {
                private final Greeting greeting;
                private int count;
                public Web(Greeting greeting) { this.greeting = greeting; }
                @jolt.web.Get("/web")
                public HttpResponse<byte[]> get() {
                    return HttpResponse.text(200, greeting.text() + " " + ++count);
                }
            }
            """;

    private static final String ADMIN = """
            package admin;
            import jolt.web.HttpResponse;
            @jolt.web.Controller
            public final class Admin {
                private int count;
                @jolt.web.Get("/admin")
                public HttpResponse<byte[]> get() { return HttpResponse.text(200, "admin " + ++count); }
            }
            """;

    private static final String FASTER_STATE = STATE.replace("return ++count", "return count += 10");
    private static final String EDITED_WEB = WEB.replace("greeting.text() +", "\"web \" + greeting.text() +");
    private static final String BROKEN_WEB = WEB.replace("greeting.text()", "greeting.missing()");
    private static final String ABORTED = "reload aborted — previous code keeps running";
    private static final String SOURCES_MATCH = "sources match the running application";

    @TempDir
    private Path directory;
    private final List<String> log = new ArrayList<>();
    private ReloadEngine<Router> engine;

    @BeforeEach
    void startApplication() throws Throwable {
        write("state/State.java", STATE);
        write("greeting/Greeting.java", GREETING);
        write("web/Web.java", WEB);
        write("admin/Admin.java", ADMIN);
        engine = newEngine();
        engine.initialize();
        assertEquals("hello 1 1 1", get("/web"));
        assertEquals("admin 1", get("/admin"));
    }

    @Test
    void rejectedEditIsAppliedOnceItsDependentIsFixed() throws IOException {
        write("greeting/Greeting.java", GREETING.replace("text()", "message()").replace("hello", "renamed"));
        engine.reload();
        assertEquals("hello 2 2 2", get("/web"));

        write("web/Web.java", WEB.replace("text()", "message()"));
        engine.reload();

        assertEquals("renamed 3 1 1", get("/web"), log::toString);
    }

    @Test
    void deletedModuleStopsAnsweringUntilItIsRestored() throws IOException {
        delete("admin/Admin.java");
        engine.reload();

        assertEquals(404, dispatch("/admin").status(), log::toString);
        assertEquals("hello 2 2 2", get("/web"), log::toString);

        write("admin/Admin.java", ADMIN);
        engine.reload();

        assertEquals("admin 1", get("/admin"), log::toString);
        assertEquals("hello 3 3 3", get("/web"), log::toString);
    }

    @Test
    void deletedModuleIsKeptWhileAnotherImportsIt() throws IOException {
        write("web/Web.java", WEB.replace("package web;", "package web;\nimport admin.Admin;"));
        engine.reload();
        log.clear();

        delete("admin/Admin.java");
        engine.reload();

        assertTrue(log.stream().anyMatch(line -> line.startsWith("compile error [web]")), log::toString);
        assertEquals("admin 2", get("/admin"));
        assertEquals("hello 2 2 1", get("/web"));

        write("web/Web.java", WEB);
        engine.reload();

        assertEquals(404, dispatch("/admin").status(), log::toString);
        assertEquals("hello 3 3 1", get("/web"), log::toString);
    }

    @Test
    void editMadeAfterInitializationIsAppliedByTheFirstReload() throws IOException {
        write("admin/Admin.java", ADMIN.replace("admin \"", "edited \""));

        engine.reload();

        assertEquals("edited 2", get("/admin"), log::toString);
    }

    @Test
    void rewritingTheSameContentKeepsEveryObject() throws IOException {
        write("state/State.java", STATE);
        engine.reload();

        assertSourcesMatchAndObjectsSurvive();
    }

    @Test
    void restoringTheRunningSourceAfterARejectedEditKeepsEveryObject() throws IOException {
        write("greeting/Greeting.java", GREETING.replace("String text()", "Missing text()"));
        engine.reload();
        assertTrue(log.stream().anyMatch(line -> line.startsWith("compile error [greeting]")), log::toString);
        assertTrue(log.contains(ABORTED), log::toString);
        assertTrue(log.stream().noneMatch(line -> line.startsWith("pending:")), log::toString);

        write("greeting/Greeting.java", GREETING);
        engine.reload();

        assertSourcesMatchAndObjectsSurvive();
    }

    @Test
    void cycleIsRejectedAndItsReplacementApplied() throws IOException {
        write("state/State.java", STATE.replace("package state;", "package state;\nimport web.Web;"));
        engine.reload();
        assertTrue(log.stream().anyMatch(line -> line.contains("dependency cycle:")), log::toString);
        assertEquals("hello 2 2 2", get("/web"));

        write("state/State.java", STATE.replace("++count", "count += 10"));
        engine.reload();

        assertEquals("hello 12 3 3", get("/web"), log::toString);
    }

    @Test
    void undecodableSourceIsRejectedAndItsReplacementApplied() throws IOException {
        Path admin = Files.write(ModuleFiles.source(directory.resolve("source"), "admin/Admin.java"), new byte[] {(byte) 0xFF});
        engine.reload();
        assertTrue(log.stream().anyMatch(line -> line.equals("ERROR not valid UTF-8: " + admin
                + " — reload rejected, previous code keeps running")), log::toString);
        assertEquals("admin 2", get("/admin"));

        write("admin/Admin.java", ADMIN.replace("admin \"", "edited \""));
        engine.reload();

        assertEquals("edited 3", get("/admin"), log::toString);
    }

    @Test
    void endlessRecursionInAConstructorIsRejected() throws IOException {
        write("greeting/Greeting.java", GREETING.replace("{ this.state = state; }",
                "{ this.state = state; new Greeting(state); }"));
        engine.reload();
        assertTrue(log.stream().anyMatch(line -> line.contains("StackOverflowError")), log::toString);
        assertEquals("hello 2 2 2", get("/web"));

        write("greeting/Greeting.java", GREETING.replace("hello", "edited"));
        engine.reload();

        assertEquals("edited 3 3 3", get("/web"), log::toString);
    }

    @Test
    void exceptionThatCannotDescribeItselfIsRejected() throws IOException {
        write("greeting/Greeting.java", GREETING.replace("{ this.state = state; }", """
                {
                    this.state = state;
                    if (true) throw new RuntimeException() {
                        @Override public String toString() { throw new IllegalStateException(); }
                    };
                }"""));

        engine.reload();

        assertTrue(log.stream().anyMatch(line -> line.startsWith("ERROR during reload: greeting.Greeting$1 ")),
                log::toString);
        assertEquals("hello 2 2 2", get("/web"));
    }

    @Test
    void fatalErrorLeavesTheReloadAndTheRunningApplicationUntouched() throws IOException {
        write("greeting/Greeting.java", GREETING.replace("{ this.state = state; }",
                "{ this.state = state; if (true) throw new OutOfMemoryError(\"test\"); }"));

        assertThrows(OutOfMemoryError.class, engine::reload);

        assertEquals("hello 2 2 2", get("/web"));
    }

    @Test
    void unreadableSourcesLeaveTheReloadForAnotherAttempt() throws IOException {
        write("admin/Admin.java", ADMIN.replace("admin \"", "edited \""));
        Path source = directory.resolve("source");
        Path away = Files.move(source, directory.resolve("away"));

        assertThrows(IOException.class, engine::reload);
        assertEquals(List.of(), log);
        assertEquals("admin 2", get("/admin"));

        Files.move(away, source);
        engine.reload();

        assertEquals("edited 3", get("/admin"), log::toString);
    }

    @Test
    void failureToWriteCompiledOutputIsRejected() throws IOException {
        Files.writeString(directory.resolve("staging"), "not a directory");
        write("admin/Admin.java", ADMIN.replace("admin \"", "edited \""));

        engine.reload();

        assertTrue(log.stream().anyMatch(line -> line.startsWith("ERROR during reload:")), log::toString);
        assertEquals("admin 2", get("/admin"));
    }

    @Test
    void methodBodiesOfTwoModulesAreReplacedTogether() throws IOException {
        String step = "package state; final class Step { static int size() { return 1; } }";
        write("state/Step.java", step);
        write("state/State.java", STATE.replace("return ++count", "return count += Step.size()"));
        engine.reload();
        assertEquals("hello 1 1 1", get("/web"), log::toString);

        write("state/Step.java", step.replace("return 1", "return 10"));
        write("state/State.java", STATE.replace("return ++count", "return count += 2 * Step.size()"));
        write("web/Web.java", EDITED_WEB);

        engine.reload();

        assertEquals("web hello 21 2 2", get("/web"), log::toString);
        assertEquals("admin 2", get("/admin"));
        assertEquals(List.of("[state.State, state.Step, web.Web]"), classesReplacedInPlace());
    }

    @Test
    void restoringEveryReplacedModuleReplacesThemAgain() throws IOException {
        write("state/State.java", FASTER_STATE);
        write("greeting/Greeting.java", GREETING.replace("hello", "edited"));
        write("web/Web.java", EDITED_WEB);
        write("admin/Admin.java", ADMIN.replace("admin \"", "edited \""));
        engine.reload();
        assertEquals("web edited 11 2 2", get("/web"), log::toString);
        assertEquals("edited 2", get("/admin"), log::toString);

        write("state/State.java", STATE);
        write("greeting/Greeting.java", GREETING);
        write("web/Web.java", WEB);
        write("admin/Admin.java", ADMIN);
        engine.reload();

        assertEquals("hello 12 3 3", get("/web"), log::toString);
        assertEquals("admin 3", get("/admin"), log::toString);
        String everyClass = "[admin.Admin, greeting.Greeting, state.State, web.Web]";
        assertEquals(List.of(everyClass, everyClass), classesReplacedInPlace());
    }

    @Test
    void incompatibleEditRecreatesEveryChangedModuleAndItsDependents() throws IOException {
        write("admin/Admin.java", ADMIN.replace("admin \"", "edited \""));
        write("greeting/Greeting.java", GREETING.replace("int count;", "int count = 100;"));

        engine.reload();

        assertEquals("edited 1", get("/admin"), log::toString);
        assertEquals("hello 2 101 1", get("/web"), log::toString);
        assertEquals(List.of(), classesReplacedInPlace());
        assertUnusedOutputs();
    }

    @Test
    void constantCopiedByAnUneditedModuleReachesAnEditedDependent() throws IOException {
        String state = STATE.replace("private int count;", "public static final int SIZE = 1; private int count;");
        String web = WEB.replace("greeting.text()", "Greeting.SIZE");
        write("state/State.java", state);
        write("greeting/Greeting.java", GREETING.replace("private int count;",
                "public static final int SIZE = State.SIZE; private int count;"));
        write("web/Web.java", web);
        engine.reload();
        assertEquals("1 1", get("/web"), log::toString);

        write("state/State.java", state.replace("SIZE = 1", "SIZE = 2"));
        write("web/Web.java", web.replace("Greeting.SIZE", "\"size \" + Greeting.SIZE"));
        engine.reload();

        assertEquals("size 2 1", get("/web"), log::toString);
        assertUnusedOutputs();
    }

    @Test
    void failedReplacementChangesNoModule() throws IOException {
        Files.delete(directory.resolve("out/web/web/Web.class"));
        write("state/State.java", FASTER_STATE);
        write("web/Web.java", EDITED_WEB);

        engine.reload();

        assertTrue(log.stream().anyMatch(line -> line.startsWith("ERROR during reload:")), log::toString);
        assertEquals("hello 2 2 2", get("/web"), log::toString);
        try (Stream<Path> outputs = Files.list(directory.resolve("out/.versions"))) {
            assertEquals(List.of(), outputs.toList());
        }
    }

    @Test
    void uncompilableEditStaysPendingWhileOthersAreApplied() throws IOException {
        write("state/State.java", FASTER_STATE);
        write("web/Web.java", BROKEN_WEB);
        engine.reload();
        assertEquals("hello 11 2 2", get("/web"), log::toString);
        assertTrue(log.stream().anyMatch(line -> line.startsWith("compile error [web]")), log::toString);
        assertPending("[web]");
        assertUnusedOutputs("web");

        log.clear();
        engine.reload();
        assertTrue(log.stream().anyMatch(line -> line.startsWith("compile error [web]")), log::toString);
        assertTrue(log.contains(ABORTED), log::toString);

        write("greeting/Greeting.java", GREETING.replace("int count;", "int count = 100;"));
        engine.reload();
        assertEquals("hello 21 101 1", get("/web"), log::toString);
        assertPending("[web]");

        log.clear();
        write("web/Web.java", EDITED_WEB);
        engine.reload();

        assertEquals("web hello 31 102 2", get("/web"), log::toString);
        assertEquals(List.of("[web.Web]"), classesReplacedInPlace());
    }

    @Test
    void dependentIsEditedWhileItsDependencyDoesNotCompile() throws IOException {
        write("state/State.java", STATE.replace("return ++count", "return missing"));
        write("web/Web.java", EDITED_WEB);

        engine.reload();

        assertEquals("web hello 2 2 2", get("/web"), log::toString);
        assertPending("[state]");
    }

    @Test
    void severalUncompilableModulesStayPending() throws IOException {
        write("state/State.java", FASTER_STATE);
        write("web/Web.java", BROKEN_WEB);
        write("admin/Admin.java", ADMIN.replace("++count", "missing"));

        engine.reload();

        assertEquals("hello 11 2 2", get("/web"), log::toString);
        assertEquals("admin 2", get("/admin"), log::toString);
        assertPending("[admin, web]");
        assertTrue(log.stream().anyMatch(line -> line.startsWith("compile error [admin]")), log::toString);
        assertTrue(log.stream().anyMatch(line -> line.startsWith("compile error [web]")), log::toString);
    }

    @Test
    void importAddedByAPendingModuleDoesNotRecreateOthers() throws IOException {
        write("state/State.java", FASTER_STATE);
        write("web/Web.java", BROKEN_WEB.replace("package web;", "package web;\nimport admin.Admin;"));

        engine.reload();

        assertEquals("hello 11 2 2", get("/web"), log::toString);
        assertPending("[web]");
    }

    @Test
    void runningVersionOfAPendingModuleIsRecreatedWithItsDependency() throws IOException {
        write("greeting/Greeting.java", GREETING.replace("int count;", "int count = 100;"));
        write("web/Web.java", BROKEN_WEB);

        engine.reload();

        assertEquals("hello 2 101 1", get("/web"), log::toString);
        assertPending("[web]");
        assertUnusedOutputs("web");
    }

    @Test
    void everythingWaitsWhenTheRunningVersionNoLongerCompiles() throws IOException {
        write("greeting/Greeting.java", GREETING.replace("text()", "message()").replace("hello", "renamed"));
        write("admin/Admin.java", ADMIN.replace("admin \"", "edited \""));
        write("web/Web.java", BROKEN_WEB);
        engine.reload();
        assertEquals("hello 2 2 2", get("/web"), log::toString);
        assertEquals("admin 2", get("/admin"), log::toString);
        assertTrue(log.contains("the running version of [web] does not compile with the other edits"), log::toString);
        assertTrue(log.contains(ABORTED), log::toString);

        write("web/Web.java", WEB.replace("text()", "message()"));
        engine.reload();

        assertEquals("renamed 3 1 1", get("/web"), log::toString);
        assertEquals("edited 1", get("/admin"), log::toString);
    }

    @Test
    void newModuleIsLeftOutUntilItCompiles() throws IOException {
        String jobs = ADMIN.replace("package admin", "package jobs").replace("/admin", "/jobs").replace("Admin", "Jobs");
        write("jobs/Jobs.java", jobs.replace("++count", "missing"));
        write("admin/Admin.java", ADMIN.replace("admin \"", "edited \""));
        engine.reload();
        assertEquals("edited 2", get("/admin"), log::toString);
        assertEquals(404, dispatch("/jobs").status());
        assertPending("[jobs]");

        write("jobs/Jobs.java", jobs);
        engine.reload();

        assertEquals("admin 1", get("/jobs"), log::toString);
        assertEquals("edited 3", get("/admin"), log::toString);
    }

    @Test
    void editThatNeedsAnUncompilableNewModuleStaysPendingWithIt() throws IOException {
        write("jobs/Jobs.java", "package jobs; public final class Jobs { missing }");
        write("web/Web.java", EDITED_WEB.replace("package web;", "package web;\nimport jobs.Jobs;"));
        write("state/State.java", FASTER_STATE);

        engine.reload();

        assertEquals("hello 11 2 2", get("/web"), log::toString);
        assertPending("[jobs, web]");
    }

    @Test
    void uneditedModuleThatLostItsImportRejectsEveryEdit() throws IOException {
        write("web/Web.java", WEB.replace("package web;", "package web;\nimport admin.Admin;"));
        engine.reload();
        delete("admin/Admin.java");
        write("state/State.java", FASTER_STATE);

        engine.reload();

        assertEquals("hello 2 2 1", get("/web"), log::toString);
        assertEquals("admin 2", get("/admin"), log::toString);
        assertTrue(log.contains(ABORTED), log::toString);
    }

    @Test
    void cycleWithTheRunningVersionOfAPendingModuleIsRejected() throws IOException {
        write("greeting/Greeting.java", GREETING.replace("package greeting;", "package greeting;\nimport web.Web;"));
        write("web/Web.java", "package web; public final class Web { missing }");

        engine.reload();

        assertTrue(log.stream().anyMatch(line -> line.startsWith("ERROR dependency cycle:")), log::toString);
        assertTrue(log.getLast().startsWith("profile: cycle-rejected"), log::toString);
        assertEquals("hello 2 2 2", get("/web"), log::toString);
    }

    @Test
    void failingConstructorRejectsTheOtherEditsToo() throws IOException {
        write("greeting/Greeting.java", GREETING.replace("{ this.state = state; }",
                "{ this.state = state; if (true) throw new IllegalStateException(); }"));
        write("web/Web.java", BROKEN_WEB);
        write("admin/Admin.java", ADMIN.replace("admin \"", "edited \""));

        engine.reload();

        assertEquals("hello 2 2 2", get("/web"), log::toString);
        assertEquals("admin 2", get("/admin"), log::toString);
        assertTrue(log.stream().anyMatch(line -> line.startsWith("ERROR during reload:")), log::toString);
        assertTrue(log.stream().noneMatch(line -> line.startsWith("pending:")), log::toString);
    }

    @Test
    void moduleWithoutAnnotationsIsPartOfTheApplication() throws Throwable {
        String text = "package text; public final class Text { public static String of(String s) { return s + \"!\"; } }";
        write("text/Text.java", text);
        write("web/Web.java", WEB.replace("package web;", "package web;\nimport text.Text;")
                .replace("greeting.text() +", "Text.of(greeting.text()) +"));
        engine = newEngine();
        engine.initialize();
        assertEquals("hello 1 1! 1", get("/web"));

        write("text/Text.java", text.replace("!", "?"));
        engine.reload();
        assertEquals("hello 2 2? 2", get("/web"), log::toString);

        write("text/Text.java", text.replace("{ public", "{ public static final int SIZE = 1; public"));
        engine.reload();
        assertEquals("hello 3 3! 1", get("/web"), log::toString);
    }

    @Test
    void moduleAddedWithoutAnnotationsCanGainAndLoseAController() throws IOException {
        write("jobs/Jobs.java", "package jobs; public final class Jobs {}");
        write("admin/Admin.java", ADMIN.replace("admin \"", "edited \""));
        engine.reload();
        assertEquals("edited 1", get("/admin"), log::toString);

        write("jobs/Jobs.java", ADMIN.replace("Admin", "Jobs").replace("admin", "jobs"));
        engine.reload();

        assertEquals("jobs 1", get("/jobs"), log::toString);
        assertEquals("edited 2", get("/admin"), log::toString);

        write("jobs/Jobs.java", "package jobs; public final class Jobs {}");
        engine.reload();
        assertEquals(404, dispatch("/jobs").status(), log::toString);

        delete("jobs/Jobs.java");
        log.clear();
        engine.reload();
        assertTrue(log.stream().anyMatch(line -> line.contains("removed=[jobs]")), log::toString);
        assertEquals("edited 3", get("/admin"), log::toString);
    }

    /** The constructor of the module below would advance the counter of a preserved object. */
    @Test
    void missingDependencyIsFoundBeforeAnyConstructorRuns() throws IOException {
        write("greeting/Greeting.java", GREETING.replace("this.state = state;", "this.state = state; state.next();"));
        write("web/Web.java", WEB.replace("(Greeting greeting)", "(Greeting greeting, StringBuilder missing)"));
        engine.reload();

        EngineTest.assertWiringRejected(log, "web/Web.java:8",
                "no bean of type java.lang.StringBuilder required by web.Web; declare a @Provides method with exactly this"
                        + " result type\n");
        assertUnusedOutputs("greeting", "web");
        assertEquals("hello 2 2 2", get("/web"), log::toString);
    }

    @Test
    void missingCodecIsFoundBeforeAnyConstructorRuns() throws IOException {
        write("greeting/Greeting.java", GREETING.replace("this.state = state;", "this.state = state; state.next();"));
        write("greeting/Text.java", """
                package greeting;
                import java.lang.reflect.Type;
                public final class Text implements jolt.web.BodyCodec {
                  public String mediaType() { return "text/plain"; }
                  public byte[] encode(Object value, String mediaType, Type type) { return new byte[0]; }
                  public Object decode(byte[] body, String mediaType, Type type) { return ""; }
                }
                """);
        write("web/Web.java", WEB.replace("private int count;", """
                private int count;
                @jolt.web.Get("/typed") @jolt.web.Produces(greeting.Text.class)
                public HttpResponse<Integer> typed() { return HttpResponse.ok(1); }
                """));
        engine.reload();

        EngineTest.assertWiringRejected(log, "web/Web.java:8",
                "no bean of type greeting.Text required by web.Web\n");
        assertEquals("hello 2 2 2", get("/web"), log::toString);
    }

    @Test
    void objectWaitsForItsDependencyWithoutDelayingOthers() throws IOException {
        String service = "package jobs; @jolt.api.Service public final class %s { public %1$s(%s) { Jobs.created += \"%1$s\"; } }";
        write("jobs/A.java", service.formatted("A", "C needed"));
        write("jobs/B.java", service.formatted("B", ""));
        write("jobs/C.java", service.formatted("C", ""));
        write("jobs/Jobs.java", """
                package jobs;
                import jolt.web.*;
                @Controller public final class Jobs {
                  static String created = "";
                  @Get("/jobs") public HttpResponse<byte[]> jobs() { return HttpResponse.text(200, created); }
                }
                """);
        engine.reload();

        assertEquals("BCA", get("/jobs"), log::toString);
    }

    @ParameterizedTest
    @CsvSource({"java.io.IOException, java.io.IOException", "Throwable, jobs.Jobs$Broken"})
    void constructorCanDeclareAnyException(String declared, String thrown) throws IOException {
        String jobs = """
                package jobs;
                import jolt.web.*;
                @Controller public final class Jobs {
                  public static final class Broken extends Throwable { Broken(String message) { super(message); } }
                  public Jobs() throws DECLARED { FAILURE }
                  @Get("/jobs") public HttpResponse<byte[]> jobs() { return HttpResponse.text(200, "jobs"); }
                }
                """.replace("DECLARED", declared);
        write("jobs/Jobs.java", jobs.replace("FAILURE", ""));
        engine.reload();
        assertEquals("jobs", get("/jobs"), log::toString);

        write("jobs/Jobs.java", jobs.replace("FAILURE", "throw new " + thrown.replace('$', '.') + "(\"no jobs\");"));
        log.clear();
        engine.reload();

        assertTrue(log.stream().anyMatch(line -> line.startsWith("ERROR during reload: " + thrown + ": no jobs")),
                log::toString);
        assertEquals("jobs", get("/jobs"), log::toString);
    }

    @Test
    void routeMethodCanDeclareAnyException() throws IOException {
        write("jobs/Text.java", """
                package jobs;
                import jolt.api.*;
                import jolt.web.*;
                import java.lang.reflect.Type;
                @Service public final class Text implements BodyCodec {
                  public String mediaType() { return "text/plain"; }
                  public byte[] encode(Object value, String mediaType, Type type) { return value.toString().getBytes(); }
                  public Object decode(byte[] body, String mediaType, Type type) { return new String(body); }
                }
                """);
        write("jobs/Jobs.java", """
                package jobs;
                import jolt.web.*;
                import java.io.IOException;
                @Controller public final class Jobs {
                  private static void check(HttpRequest request) throws IOException {
                    if (request.method().equals("POST")) throw new IOException("no jobs");
                  }
                  @Get("/raw") @Post("/raw") public HttpResponse<byte[]> raw(HttpRequest request) throws Throwable {
                    check(request);
                    return HttpResponse.text(200, "raw");
                  }
                  @Get("/typed") @Post("/typed") @Produces(Text.class)
                  public HttpResponse<Integer> typed(HttpRequest request) throws Throwable {
                    check(request);
                    return HttpResponse.ok(7);
                  }
                }
                """);
        engine.reload();

        assertEquals("raw", get("/raw"), log::toString);
        assertEquals("7", get("/typed"), log::toString);
        for (String path : List.of("/raw", "/typed")) {
            HttpRequest failing = new HttpRequest("POST", path, Map.of(), HttpHeaders.empty(), new byte[0]);
            assertEquals("no jobs", assertThrows(IOException.class,
                    () -> engine.use(router -> router.dispatch(failing))).getMessage());
        }
        Error error = new Error("not wrapped");
        assertSame(error, assertThrows(Error.class, () -> engine.use(_ -> { throw error; })));
    }

    @Test
    void logNamesDifferingFilesAndRemovedModules() throws IOException {
        write("state/State.java", STATE.replace("++count", "count += 10"));
        delete("admin/Admin.java");
        engine.reload();

        assertTrue(log.contains("change detected: [admin/src/main/java/admin/Admin.java, state/src/main/java/state/State.java]"), log::toString);
        assertTrue(log.stream().anyMatch(line -> line.startsWith("tier 2: changes in [state]")
                && line.contains("removed=[admin]")), log::toString);
    }

    /** Used outputs leave the staging directory; those of rejected or repeated compilations stay. */
    private void assertUnusedOutputs(String... modules) throws IOException {
        try (Stream<Path> unused = Files.list(directory.resolve("staging"))) {
            assertEquals(List.of(modules), unused.map(output -> output.getFileName().toString().split("-")[0]).sorted().toList());
        }
    }

    private void assertPending(String modules) {
        assertTrue(log.stream().anyMatch(line -> line.startsWith("pending: " + modules + " ")), log::toString);
    }

    private List<String> classesReplacedInPlace() {
        String prefix = "tier 1: hot-swapped ";
        return log.stream().filter(line -> line.startsWith(prefix))
                .map(line -> line.substring(prefix.length(), line.indexOf(']') + 1)).toList();
    }

    private void assertSourcesMatchAndObjectsSurvive() {
        assertTrue(log.contains(SOURCES_MATCH), log::toString);
        assertEquals("hello 2 2 2", get("/web"), log::toString);
        assertEquals("admin 2", get("/admin"), log::toString);
    }

    private ReloadEngine<Router> newEngine() throws URISyntaxException {
        Path framework = Path.of(ReloadEngine.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        return new ReloadEngine<>(directory.resolve("source"), directory.resolve("out"), directory.resolve("staging"),
                framework, LibraryBuilder.noLibraries(directory.resolve("source")),
                SettingSources.read(Map.of(), Map.of(), directory.resolve("application.properties")),
                EndLimits.DEFAULT.closing(), Router::of, _ -> {}, log::add);
    }

    private void delete(String file) throws IOException { Files.delete(ModuleFiles.source(directory.resolve("source"), file)); }

    private void write(String file, String text) throws IOException {
        ModuleFiles.write(directory.resolve("source"), file, text);
    }

    private String get(String path) {
        HttpResponse<byte[]> response = dispatch(path);
        assertEquals(200, response.status(), log::toString);
        return new String(response.body(), StandardCharsets.UTF_8);
    }

    private HttpResponse<byte[]> dispatch(String path) {
        HttpRequest request = new HttpRequest("GET", path, Map.of(), HttpHeaders.empty(), new byte[0]);
        try {
            return engine.use(router -> router.dispatch(request));
        } catch (Throwable e) {
            throw new AssertionError("request failed: " + path, e);
        }
    }
}
