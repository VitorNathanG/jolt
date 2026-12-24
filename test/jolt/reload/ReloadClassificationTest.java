package jolt.reload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import jolt.config.SettingSources;
import jolt.library.LibraryBuilder;
import jolt.lifecycle.EndLimits;
import jolt.web.HttpHeaders;
import jolt.web.HttpRequest;
import jolt.web.runtime.Router;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Edits the middle of three modules and observes which objects survive: a new object restarts its counter. */
class ReloadClassificationTest {
    private static final String STATE = """
            package state;
            @jolt.api.Service
            public final class State {
                private int count;
                public int next() { return ++count; }
                public String text() { return "state1"; }
            }
            """;

    /** The constructor joins two application types, which only a module class loader can resolve. */
    private static final String GREETING = """
            package greeting;
            import state.State;
            @jolt.api.Service
            public final class Greeting {
                public static final String SHARED = "shared1";
                private static final String PRIVATE = "private1";
                private static String fromStatic = "static1";
                private String fromField = "field1";
                private final String fromConstructor;
                private final Style style;
                private int count;
                public Greeting(State state) {
                    fromConstructor = "constructor1";
                    style = state.text().isEmpty() ? new Loud() : new Quiet();
                }
                public int next() { return ++count; }
                public String values() {
                    return "method1 " + PRIVATE + " " + fromStatic + " " + fromField + " " + fromConstructor;
                }
                interface Style {}
                static final class Loud implements Style {}
                static final class Quiet implements Style {}
            }
            """;

    private static final String WEB = """
            package web;
            import greeting.Greeting;
            import state.State;
            import jolt.web.HttpResponse;
            @jolt.web.Controller
            public final class Web {
                private final State state;
                private final Greeting greeting;
                private int count;
                public Web(State state, Greeting greeting) { this.state = state; this.greeting = greeting; }
                @jolt.web.Get("/values")
                public HttpResponse<byte[]> values() {
                    return HttpResponse.text(200, state.text() + " " + Greeting.SHARED + " " + greeting.values());
                }
                @jolt.web.Get("/counts")
                public HttpResponse<byte[]> counts() {
                    return HttpResponse.text(200, state.next() + " " + greeting.next() + " " + ++count);
                }
            }
            """;

    private static final String INITIAL_VALUES = "state1 shared1 method1 private1 static1 field1 constructor1";

    @TempDir
    private Path directory;
    private final List<String> log = new ArrayList<>();
    private ReloadEngine<Router> engine;

    @BeforeEach
    void startApplication() throws Throwable {
        write("state/State.java", STATE);
        write("greeting/Greeting.java", GREETING);
        write("web/Web.java", WEB);
        Path framework = Path.of(ReloadEngine.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        engine = new ReloadEngine<>(directory.resolve("source"), directory.resolve("out"), directory.resolve("staging"),
                framework, LibraryBuilder.noLibraries(directory.resolve("source")),
                SettingSources.read(Map.of(), Map.of(), directory.resolve("application.properties")),
                EndLimits.DEFAULT.closing(), Router::of, _ -> {}, log::add);
        engine.initialize();
        assertEquals(INITIAL_VALUES, get("/values"));
        assertEquals("1 1 1", get("/counts"));
    }

    @ParameterizedTest
    @CsvSource({"method1, method2", "private1, private2"})
    void editsOutsideInitializationKeepEveryObject(String before, String after) throws IOException {
        edit("greeting/Greeting.java", GREETING, before, after);

        assertEquals(INITIAL_VALUES.replace(before, after), get("/values"), log::toString);
        assertEquals("2 2 2", get("/counts"), log::toString);
    }

    @ParameterizedTest
    @CsvSource({"shared1, shared2", "static1, static2", "field1, field2", "constructor1, constructor2"})
    void editsOfInitializationRecreateTheModuleAndItsDependents(String before, String after) throws IOException {
        edit("greeting/Greeting.java", GREETING, before, after);

        assertEquals(INITIAL_VALUES.replace(before, after), get("/values"), log::toString);
        assertEquals("2 1 1", get("/counts"), log::toString);
    }

    @Test
    void preservedModuleStaysReplaceableInPlaceAfterItsDependentsAreRecreated() throws IOException {
        edit("greeting/Greeting.java", GREETING, "field1", "field2");
        assertEquals("2 1 1", get("/counts"), log::toString);

        edit("state/State.java", STATE, "state1", "state2");

        assertEquals("state2 shared1 method1 private1 static1 field2 constructor1", get("/values"), log::toString);
        assertEquals("3 2 2", get("/counts"), log::toString);
    }

    private void edit(String file, String source, String before, String after) throws IOException {
        assertTrue(source.contains(before));
        write(file, source.replace(before, after));
        engine.reload();
    }

    private Path write(String file, String text) throws IOException {
        Path path = directory.resolve("source").resolve(file);
        Files.createDirectories(path.getParent());
        return Files.writeString(path, text);
    }

    private String get(String path) {
        HttpRequest request = new HttpRequest("GET", path, Map.of(), HttpHeaders.empty(),
                new byte[0]);
        try {
            return new String(engine.use(router -> router.dispatch(request)).body(), StandardCharsets.UTF_8);
        } catch (Throwable e) {
            throw new AssertionError("request failed: " + path, e);
        }
    }
}
