package jolt.reload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The lower module plugins lists the implementations of upper modules. The object of zeta is created before the one of
 * alpha, which needs it, but the list has the order of the class names.
 */
class ListReloadTest extends EngineTest {
    private static final String HOST = """
            package plugins;
            import java.util.Iterator;
            import java.util.List;
            import java.util.stream.Collectors;
            import java.util.stream.Stream;
            import jolt.web.*;
            @Controller
            public final class Host {
                private final List<Plugin> plugins;
                private final String first;
                private final Iterator<Plugin> iterator;
                private final Stream<Plugin> stream;
                private final List<Plugin> sublist;
                private final List<Plugin> reversed;
                private List<Plugin> remembered;
                private int count;
                public Host(List<Plugin> plugins) {
                    this.plugins = plugins;
                    first = names(plugins.stream());
                    iterator = plugins.iterator();
                    stream = plugins.stream();
                    sublist = plugins.subList(0, plugins.size());
                    reversed = plugins.reversed();
                    remembered = List.copyOf(plugins);
                }
                public static String names(Stream<Plugin> plugins) {
                    return plugins.map(Plugin::name).collect(Collectors.joining(" "));
                }
                public String names() { return names(plugins.stream()); }
                @Get("/first") public HttpResponse<byte[]> first() { return HttpResponse.text(200, first); }
                /** The count, all plugins, and those whose element is one of the remembered objects. */
                @Get("/plugins") public HttpResponse<byte[]> plugins() {
                    Stream<Plugin> kept = plugins.stream().filter(plugin -> remembered.stream().anyMatch(old -> old == plugin));
                    return HttpResponse.text(200, ++count + ": " + names() + " | " + names(kept));
                }
                @Get("/remember") public HttpResponse<byte[]> remember() {
                    remembered = List.copyOf(plugins);
                    return HttpResponse.text(200, "remembered");
                }
                @Get("/views") public HttpResponse<byte[]> views() {
                    StringBuilder iterated = new StringBuilder();
                    iterator.forEachRemaining(plugin -> iterated.append(plugin.name()).append(' '));
                    return HttpResponse.text(200, iterated + "| " + names(stream) + " | " + names(sublist.stream())
                            + " | " + names(reversed.stream()));
                }
                @Get("/contract") public HttpResponse<byte[]> contract() {
                    List<Plugin> copy = List.copyOf(plugins);
                    String modified = "modified";
                    try {
                        plugins.add(null);
                    } catch (UnsupportedOperationException e) {
                        modified = "unmodifiable";
                    }
                    return HttpResponse.text(200, modified + " " + plugins.equals(copy) + " " + copy.equals(plugins)
                            + " " + (plugins.hashCode() == copy.hashCode()));
                }
            }
            """;

    private static final String FIRST = """
            package zeta;
            import plugins.Plugin;
            @jolt.api.Service
            public final class First implements Plugin {
                private final String name = "first";
                public String name() { return name; }
            }
            """;

    private static final String SECOND = """
            package alpha;
            import plugins.Plugin;
            import zeta.First;
            @jolt.api.Service
            public final class Second implements Plugin {
                public Second(First first) {}
                public String name() { return "second"; }
            }
            """;

    private static final String MIDDLE = """
            package middle;
            import plugins.Plugin;
            @jolt.api.Service
            public final class Middle implements Plugin {
                private final String name = "middle";
                public String name() { return name; }
            }
            """;

    /** Recreated together with the implementations, and calls the preserved host in its constructor. */
    private static final String PROBE = """
            package alpha;
            import middle.Middle;
            import plugins.Host;
            import zeta.First;
            import jolt.web.*;
            @Controller
            public final class Probe {
                private final String seen;
                public Probe(First first, Middle middle, Host host) { seen = host.names(); }
                @Get("/probe") public HttpResponse<byte[]> seen() { return HttpResponse.text(200, seen); }
            }
            """;

    @BeforeEach
    void startApplication() throws Throwable {
        write("plugins/Plugin.java", "package plugins; public interface Plugin { String name(); }");
        write("plugins/Host.java", HOST);
        write("zeta/First.java", FIRST);
        write("alpha/Second.java", SECOND);
        engine.initialize();
    }

    @Test
    void listHasAllImplementationsInTheOrderOfTheirNames() {
        assertEquals("second first", get("/first"));
        assertEquals("1: second first | second first", get("/plugins"));
        assertEquals("unmodifiable true true true", get("/contract"));
    }

    @Test
    void consumerSurvivesChangesToItsImplementations() throws IOException {
        write("zeta/First.java", FIRST.replace("return name", "return name + \"!\""));
        engine.reload();
        assertEquals("1: second first! | second first!", get("/plugins"), log::toString);
        assertTrue(log.stream().anyMatch(line -> line.startsWith("tier 1: ")), log::toString);

        String recreated = FIRST.replace("\"first\"", "\"recreated\"");
        write("zeta/First.java", recreated);
        engine.reload();
        assertEquals("2: second recreated | second recreated", get("/plugins"), log::toString);

        write("middle/Middle.java", MIDDLE);
        engine.reload();
        assertEquals("3: second middle recreated | second recreated", get("/plugins"), log::toString);
        get("/remember");

        write("middle/Middle.java", MIDDLE.replace("\"middle\"", "\"center\""));
        engine.reload();
        assertEquals("4: second center recreated | second center recreated", get("/plugins"), log::toString);

        write("zeta/First.java", recreated.replace("implements Plugin", ""));
        engine.reload();
        assertEquals("5: second center | second center", get("/plugins"), log::toString);

        write("zeta/First.java", FIRST.replace("\"first\"", "\"restored\""));
        engine.reload();
        assertEquals("6: second center restored | second center", get("/plugins"), log::toString);

        delete("alpha/Second.java");
        delete("middle/Middle.java");
        delete("zeta/First.java");
        engine.reload();
        assertEquals("7:  | ", get("/plugins"), log::toString);
        assertEquals("unmodifiable true true true", get("/contract"));
        assertEquals("second recreated | second recreated | second recreated | recreated second", get("/views"));
    }

    @Test
    void preservedConsumerHasTheOldListUntilPublication() throws IOException {
        write("zeta/First.java", FIRST.replace("\"first\"", "\"recreated\""));
        write("middle/Middle.java", MIDDLE);
        write("alpha/Probe.java", PROBE);
        engine.reload();

        assertEquals("second first", get("/probe"), log::toString);
        assertEquals("1: second middle recreated | second recreated", get("/plugins"));
    }

    @Test
    void rejectionAfterEveryConstructorKeepsTheOldList() throws IOException {
        write("taken/Taken.java", """
                package taken;
                import jolt.web.*;
                @Controller public final class Taken {
                    @Get("/probe") public HttpResponse<byte[]> get() { return HttpResponse.text(200, "taken"); }
                }
                """);
        engine.reload();
        write("zeta/First.java", FIRST.replace("\"first\"", "\"recreated\""));
        write("middle/Middle.java", MIDDLE);
        write("alpha/Probe.java", PROBE);
        engine.reload();

        assertRejectedFor("duplicate route GET /probe");
        assertEquals("1: second first | second first", get("/plugins"), log::toString);
    }

    @Test
    void implementationThatAsksForTheListIsACycle() throws IOException {
        get("/plugins");
        write("alpha/Second.java", SECOND.replace("First first", "First first,\njava.util.List<Plugin> plugins"));
        engine.reload();

        assertWiringRejected(log, "alpha/Second.java:7",
                "dependency cycle between objects: alpha.Second -> alpha.Second\n");
        assertEquals("2: second first | second first", get("/plugins"), log::toString);
    }

    @Test
    void oneConstructorAsksForTheOnlyImplementationAndTheList() throws IOException {
        write("clock/Clock.java", "package clock; public interface Clock { int time(); }");
        write("clock/RealClock.java", "package clock; @jolt.api.Service public final class RealClock implements Clock {"
                + " public int time() { return 7; } }");
        write("clock/Clocks.java", """
                package clock;
                import java.util.List;
                import jolt.web.*;
                @Controller public final class Clocks {
                    private final String seen;
                    public Clocks(Clock clock, List<Clock> clocks) {
                        seen = clock.time() + " " + clocks.getFirst().time() + " " + clocks.contains(clock);
                    }
                    @Get("/clocks") public HttpResponse<byte[]> seen() { return HttpResponse.text(200, seen); }
                }
                """);
        engine.reload();

        assertEquals("7 7 false", get("/clocks"), log::toString);
    }
}
