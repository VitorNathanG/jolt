package jolt.reload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Errors about dependencies between modules point to the source that was compiled. */
class WiringErrorTest extends EngineTest {
    private static final String CODEC = """
            implements jolt.web.BodyCodec {
                public String mediaType() { return "text/plain"; }
                public byte[] encode(Object value, String mediaType, java.lang.reflect.Type type) {
                    return value.toString().getBytes();
                }
                public Object decode(byte[] body, String mediaType, java.lang.reflect.Type type) { return ""; }
            }
            """;

    private static final String USER = """
            package state;
            @jolt.web.Controller public final class User {
                private final Port port;
                public User(Port port) { this.port = port; }
                @jolt.web.Get("/port") public jolt.web.HttpResponse<byte[]> get() {
                    return jolt.web.HttpResponse.text(200, port.name());
                }
            }
            """;

    private static final String ADAPTER = """
            package mail;
            @jolt.api.Service public final class Adapter implements state.Port {
                public String name() { return "mail"; }
            }
            """;

    @Test
    void startReportsAllMissingAndAmbiguousDependencies() throws IOException {
        write("alpha/Needs.java", """
                package alpha;
                @jolt.api.Service public final class Needs {
                \tpublic Needs(
                \t\t@Deprecated
                \t\tfinal Runnable task,
                \t\t/* \uD83D\uDE42 */ java.util.Comparator<String> order) {}
                }
                """);
        write("zeta/Port.java", "package zeta; public interface Port {}");
        write("zeta/First.java", "package zeta; @jolt.api.Service public final class First implements Port {}");
        write("zeta/Second.java", "package zeta; @jolt.api.Service public final class Second implements Port {}");
        write("zeta/User.java", "package zeta;\r\n"
                + "@jolt.api.Service public final class User { public User(Port port) {} }\r\n");
        write("zeta/Loop.java", "package zeta; public interface Loop {}");
        write("zeta/Looping.java", "package zeta; @jolt.api.Service public final class Looping implements Loop {"
                + " public Looping(Loop loop) {} }");

        assertStartFails("initial application wiring failed");

        assertEquals(List.of(
                "compile error [alpha] " + source("alpha/Needs.java") + ":5: error: no bean implements java.lang.Runnable"
                        + " required by alpha.Needs; declare a @Provides method with exactly this result type\n\t\tfinal Runnable task,\n\t\t      ^",
                "compile error [alpha] " + source("alpha/Needs.java") + ":6: error: no bean implements"
                        + " java.util.Comparator<java.lang.String> required by alpha.Needs; declare a @Provides method with exactly"
                        + " this result type\n"
                        + "\t\t/* \uD83D\uDE42 */ java.util.Comparator<String> order) {}\n\t\t         ^",
                "compile error [zeta] " + source("zeta/User.java") + ":2: error: several beans implement zeta.Port"
                        + " required by zeta.User: zeta.First, zeta.Second\n"
                        + "@jolt.api.Service public final class User { public User(Port port) {} }\n"
                        + " ".repeat(56) + "^"), log);
    }

    /** The routes of a controller are sorted by path. */
    @Test
    void missingCodecIsReportedAtItsFirstAnnotation() throws IOException {
        write("text/Text.java", "package text; public final class Text " + CODEC);
        write("web/Web.java", """
                package web;
                import jolt.web.*;
                @Controller public final class Web {
                    @Get("/z")
                    @Produces(text.Text.class) public HttpResponse<Integer> last() { return HttpResponse.ok(1); }
                    @Get("/a")
                    @Produces(text.Text.class) public HttpResponse<Integer> first() { return HttpResponse.ok(1); }
                }
                """);

        assertStartFails("initial application wiring failed");

        assertEquals(1, log.size(), log::toString);
        assertTrue(log.getFirst().startsWith("compile error [web] " + source("web/Web.java")
                + ":5: error: no bean of type text.Text required by web.Web\n"), log::toString);
    }

    @Test
    void nestedClassesAndTypeVariablesAreWired() throws Throwable {
        write("state/Stores.java", """
                package state;
                public final class Stores {
                    @jolt.api.Service public static final class Memory { public int size() { return 3; } }
                    public static final class Missing {}
                    @jolt.api.Service public static final class Text %s
                }
                """.formatted(CODEC));
        String web = """
                package web;
                import jolt.web.*;
                @Controller public final class Web {
                    private final state.Stores.Memory memory;
                    public <T extends state.Stores.Memory> Web(T memory) { this.memory = memory; }
                    @Get("/size") @Produces(state.Stores.Text.class)
                    public HttpResponse<Integer> size() { return HttpResponse.ok(memory.size()); }
                }
                """;
        write("web/Web.java", web);
        engine.initialize();
        assertEquals("3", get("/size"));

        write("web/Web.java", web.replace("T memory)", "T memory,\nstate.Stores.Missing missing,\nString[] names,\nint size)"));
        engine.reload();

        assertWiringRejected(log, "web/Web.java:6", "no bean of type state.Stores$Missing required by web.Web\n");
        assertWiringRejected(log, "web/Web.java:7", "no bean of type [Ljava.lang.String; required by web.Web");
        assertWiringRejected(log, "web/Web.java:8", "no bean of type int required by web.Web");
        assertEquals("3", get("/size"), log::toString);
    }

    @Test
    void errorShowsTheRunningSourceOfItsModule() throws Throwable {
        write("state/Port.java", "package state; public interface Port { String name(); }");
        write("state/User.java", USER);
        write("mail/Adapter.java", ADAPTER);
        engine.initialize();
        write("state/User.java", USER.replace("package state;", "package state;\n\n"));
        engine.reload();
        assertTrue(log.stream().anyMatch(line -> line.startsWith("tier 1:")), log::toString);

        write("mail/Adapter.java", ADAPTER.replace("implements state.Port ", ""));
        engine.reload();
        assertWiringRejected(log, "state/User.java:6", "no bean implements state.Port required by state.User");

        log.clear();
        write("state/User.java", USER.replace("package state;", "package state;\n\n\n\n")
                .replace("Port port)", "Port port, )"));
        engine.reload();

        assertTrue(log.stream().anyMatch(line -> line.contains("state/User.java:8")), log::toString);
        assertWiringRejected(log, "state/User.java:6", "no bean implements state.Port required by state.User\n"
                + "    public User(Port port) { this.port = port; }\n");
        assertTrue(log.stream().noneMatch(line -> line.startsWith("pending:")), log::toString);
        assertEquals("mail", get("/port"), log::toString);
    }

    private void assertStartFails(String reason) {
        var failure = assertThrows(IllegalStateException.class, engine::initialize);
        assertEquals(reason, failure.getMessage(), log::toString);
    }
}
