package jolt.reload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import jolt.api.HttpHeaders;
import jolt.api.HttpRequest;
import jolt.api.HttpResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
            import jolt.api.HttpResponse;
            @jolt.api.Controller
            public final class Web {
                private final Greeting greeting;
                private int count;
                public Web(Greeting greeting) { this.greeting = greeting; }
                @jolt.api.Get("/web")
                public HttpResponse<byte[]> get() {
                    return HttpResponse.text(200, greeting.text() + " " + ++count);
                }
            }
            """;

    private static final String ADMIN = """
            package admin;
            import jolt.api.HttpResponse;
            @jolt.api.Controller
            public final class Admin {
                private int count;
                @jolt.api.Get("/admin")
                public HttpResponse<byte[]> get() { return HttpResponse.text(200, "admin " + ++count); }
            }
            """;

    private static final String SOURCES_MATCH = "sources match the running application";

    @TempDir
    private Path directory;
    private final List<String> log = new ArrayList<>();
    private ReloadEngine engine;

    @BeforeEach
    void startApplication() throws Exception {
        write("state/State.java", STATE);
        write("greeting/Greeting.java", GREETING);
        write("web/Web.java", WEB);
        write("admin/Admin.java", ADMIN);
        Path framework = Path.of(ReloadEngine.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        engine = new ReloadEngine(directory.resolve("source"), directory.resolve("out"), directory.resolve("staging"),
                framework, log::add);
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
        Path admin = Files.write(directory.resolve("source/admin/Admin.java"), new byte[] {(byte) 0xFF});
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
    void logNamesDifferingFilesAndRemovedModules() throws IOException {
        write("state/State.java", STATE.replace("++count", "count += 10"));
        delete("admin/Admin.java");
        engine.reload();

        assertTrue(log.contains("change detected: [admin/Admin.java, state/State.java]"), log::toString);
        assertTrue(log.stream().anyMatch(line -> line.startsWith("tier 2: changes in [state]")
                && line.contains("removed=[admin]")), log::toString);
    }

    private void assertSourcesMatchAndObjectsSurvive() {
        assertTrue(log.contains(SOURCES_MATCH), log::toString);
        assertEquals("hello 2 2 2", get("/web"), log::toString);
        assertEquals("admin 2", get("/admin"), log::toString);
    }

    private void delete(String file) throws IOException { Files.delete(directory.resolve("source").resolve(file)); }

    private void write(String file, String text) throws IOException {
        Path path = directory.resolve("source").resolve(file);
        Files.createDirectories(path.getParent());
        Files.writeString(path, text);
    }

    private String get(String path) {
        HttpResponse<byte[]> response = dispatch(path);
        assertEquals(200, response.status(), log::toString);
        return new String(response.body(), StandardCharsets.UTF_8);
    }

    private HttpResponse<byte[]> dispatch(String path) {
        return engine.dispatch(new HttpRequest("GET", path, Map.of(), HttpHeaders.empty(),
                new ByteArrayInputStream(new byte[0])));
    }
}
