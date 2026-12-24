package jolt.reload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** Runs applications whose modules have a module-info.java or not. */
class ModuleDeclarationReloadTest extends EngineTest {
    private static final String STATE = "module state { requires jolt; requires java.se; exports state; }";

    private static final String MAIL = """
            package state.internal;
            @jolt.api.Service
            public final class Mail implements state.Notifier {
                private int sent;
                public String send(jolt.web.HttpRequest request) { return "mail " + request.path() + " " + ++sent; }
            }
            """;

    private void start() throws Throwable {
        write("state/module-info.java", STATE);
        write("state/Notifier.java",
                "package state; public interface Notifier { String send(jolt.web.HttpRequest request); }");
        write("state/internal/Mail.java", MAIL);
        write("web/Web.java", """
                package web;
                import jolt.web.*;
                import state.Notifier;
                @Controller
                public final class Web {
                    private final Notifier notifier;
                    private int calls;
                    public Web(Notifier notifier) { this.notifier = notifier; }
                    @Get("/send") public HttpResponse<byte[]> send(HttpRequest request) {
                        return HttpResponse.text(200, ++calls + " " + notifier.send(request));
                    }
                }
                """);
        engine.initialize();
    }

    @Test
    void hiddenImplementationIsInjectedAndEditedInPlace() throws Throwable {
        start();
        assertEquals("1 mail /send 1", get("/send"));

        write("state/internal/Mail.java", MAIL.replace("mail \"", "edited \""));
        write("state/module-info.java", "/** Notifications. */\n" + STATE);
        engine.reload();

        assertEquals("2 edited /send 2", get("/send"), log::toString);
    }

    /** The compiler allows the name, and no package is hidden from the generated classes at run time. */
    @Test
    void inheritedTypeOfAHiddenPackageCanBeInjected() throws Throwable {
        write("state/module-info.java", STATE);
        write("state/Base.java", "package state; public class Base extends state.internal.Hidden {}");
        write("state/internal/Hidden.java", """
                package state.internal;
                public class Hidden {
                    @jolt.api.Service public static class Rows { @Override public String toString() { return "3 rows"; } }
                }
                """);
        write("web/Web.java", """
                package web;
                import jolt.web.*;
                @Controller public class Web extends state.Base {
                    private final Rows rows;
                    public Web(Rows rows) { this.rows = rows; }
                    @Get("/rows") public HttpResponse<byte[]> rows() { return HttpResponse.text(200, "" + rows); }
                }
                """);
        engine.initialize();

        assertEquals("3 rows", get("/rows"), log::toString);
    }

    @Test
    void removedExportInUseRejectsTheReload() throws Throwable {
        start();
        assertEquals("1 mail /send 1", get("/send"));

        write("state/module-info.java", STATE.replace("exports state;", ""));
        engine.reload();

        assertTrue(log.stream().anyMatch(line -> line.contains("[web]") && line.contains("package state is not visible")),
                log::toString);
        assertTrue(log.stream().anyMatch(line -> line.contains("reload aborted")), log::toString);
        assertEquals("2 mail /send 2", get("/send"));
    }

    @Test
    void invalidDeclarationIsHeldBackWhileOtherEditsAreApplied() throws Throwable {
        start();
        write("jobs/Jobs.java", "package jobs; public class Jobs {}");
        engine.reload();

        write("jobs/module-info.java", "module jobs {}");
        write("state/internal/Mail.java", MAIL.replace("mail \"", "edited \""));
        engine.reload();

        assertTrue(log.stream().anyMatch(line -> line.contains("the module must require jolt")), log::toString);
        assertTrue(log.stream().anyMatch(line -> line.startsWith("pending: [jobs]")), log::toString);
        assertEquals("1 edited /send 1", get("/send"), log::toString);
    }

    @Test
    void requirementWithoutAnImportConnectsToAModuleWithoutADeclaration() throws Throwable {
        String limits = "package state; public class Limits { public static final int MAXIMUM = 1;"
                + " public static java.sql.Date date() { return new java.sql.Date(0); } }";
        String web = """
                package web;
                import jolt.web.*;
                @Controller
                public final class Web {
                    @Get("/limit") public HttpResponse<byte[]> limit() {
                        return HttpResponse.text(200, "limit " + state.Limits.MAXIMUM);
                    }
                }
                """;
        write("state/Limits.java", limits);
        write("web/module-info.java", "module web { requires jolt; requires state; }");
        write("web/Web.java", web);
        engine.initialize();
        assertEquals("limit 1", get("/limit"));

        write("state/Limits.java", limits.replace("= 1", "= 2"));
        engine.reload();
        assertEquals("limit 2", get("/limit"), log::toString);

        write("web/Web.java", web.replace("state.Limits.MAXIMUM", "new java.sql.Date(0)"));
        engine.reload();
        assertTrue(log.stream().anyMatch(line -> line.contains("package java.sql is not visible")), log::toString);
        assertEquals("limit 2", get("/limit"));
    }

    @Test
    void modulesWithoutDeclarationsUseTheWholeJdkAndIndirectModules() throws Throwable {
        write("state/internal/Names.java",
                "package state.internal; public class Names { public static String first() { return \"Ada\"; } }");
        write("greeting/Greeting.java", """
                package greeting;
                import state.internal.Names;
                public class Greeting { public static String text() { return "Hello " + Names.first(); } }
                """);
        write("web/Web.java", """
                package web;
                import greeting.Greeting;
                import jolt.web.*;
                @Controller
                public final class Web {
                    @Get("/") public HttpResponse<byte[]> get() {
                        return HttpResponse.text(200, Greeting.text() + " " + state.internal.Names.first() + " "
                                + com.sun.net.httpserver.HttpServer.class.getSimpleName());
                    }
                }
                """);
        engine.initialize();

        assertEquals("Hello Ada Ada HttpServer", get("/"));
    }
}
