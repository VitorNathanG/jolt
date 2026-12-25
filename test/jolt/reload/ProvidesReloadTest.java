package jolt.reload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.ref.WeakReference;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import jolt.config.SettingSources;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The module pool has the resource with one of its records and depends on conf, which has the other, and on help. The module
 * user receives the resource and depends on none of them. The module state survives all reloads and has the events.
 */
class ProvidesReloadTest extends EngineTest {
    /** Each stream passes every close on to an object that records it. */
    private static final String CALLS = """
            package state;
            import java.io.InputStream;
            import java.util.*;
            import java.util.concurrent.ConcurrentLinkedQueue;
            import java.util.zip.*;
            public final class Calls {
                static final Queue<String> events = new ConcurrentLinkedQueue<>();
                public static void add(String event) { events.add(event); }
                public static CheckedInputStream open(String name) {
                    events.add("open " + name);
                    return new CheckedInputStream(new InputStream() {
                        public int read() { return -1; }
                        public void close() { events.add("close " + name); }
                    }, new CRC32());
                }
            }
            """;

    private static final String EVENTS = """
            package state;
            @jolt.api.Service public final class Events implements java.util.function.Supplier<java.util.Queue<String>> {
                public java.util.Queue<String> get() { return Calls.events; }
            }
            """;

    private static final String SETTINGS = """
            package conf;
            import java.util.*;
            import jolt.api.*;
            @Config("pool") public record Settings(@Default("1") int size, @Default("ONE") Plain plain,
                    @Default("ONE") List<Element> elements, Optional<Maybe> maybe) {
                public int doubled() { return size * 2; }
            }
            """;

    private static final String RESOURCES = """
            package pool;
            import java.util.zip.CheckedInputStream;
            public final class Resources {
                @jolt.api.Provides public static CheckedInputStream stream(conf.Settings settings, Own own) throws java.io.IOException {
                    Object nested = new Object() { public String toString() { return "nested"; } };
                    return state.Calls.open("stream" + Suffix.of() + settings.size() + help.Help.CONSTANT.length() + help.Help.text());
                }
            }
            class Suffix { static String of() { return " "; } }
            """;

    /** A service with a version, which decides whether a reload recreates its module. */
    private static final String PART = """
            package %1$s;
            @jolt.api.Service public final class Part implements AutoCloseable {
                private final String version = "1";
                public void close() { state.Calls.add("close %1$s " + version); }
            }
            """;

    private static final String USER = """
            package %1$s;
            @jolt.api.Service public final class User implements java.util.function.Supplier<Object>, AutoCloseable {
                private final Object resource;
                private final String version = "1";
                public User(%2$s resource) { this.resource = resource; }
                public Object get() { return resource; }
                public void close() { state.Calls.add("close %1$s " + version); }
            }
            """;

    /** The class of the resource with another body of its method. */
    private static final String METHOD = """
            package pool;
            import java.util.zip.CheckedInputStream;
            public final class Resources {
                @jolt.api.Provides public static CheckedInputStream stream() throws java.io.IOException { %s }
            }
            """;

    private static final String STREAM = "java.util.zip.CheckedInputStream";

    private ReloadEngine<Map<String, Supplier<?>>> application;

    @BeforeEach
    void createApplication() throws URISyntaxException { application = newEngine(EngineTest::byClassName); }

    private void start() throws Throwable {
        write("state/Calls.java", CALLS);
        write("state/Events.java", EVENTS);
        write("conf/Settings.java", SETTINGS);
        for (String name : List.of("Plain", "Element", "Maybe"))
            write("conf/" + name + ".java", "package conf; public enum " + name + " { ONE(1); " + name + "(int value) {} }");
        for (String name : List.of("Own", "Other"))
            write("pool/" + name + ".java", "package pool; @jolt.api.Config(\"" + name.toLowerCase() + "\") public record " + name
                    + "(@jolt.api.Default(\"1\") int value) { public int doubled() { return value * 2; } }");
        write("help/Help.java", """
                package help;
                public final class Help {
                    public static final String CONSTANT = "a";
                    public static String text() { return ""; }
                }
                """);
        write("pool/Resources.java", RESOURCES);
        write("pool/Part.java", PART.formatted("pool"));
        write("user/User.java", USER.formatted("user", STREAM));
        application.initialize();
        assertEquals(List.of("open stream 11"), events());
    }

    private void reload(String outcome) throws Exception { reloadElsewhere(application, outcome); }

    private void edit(String file, String text, String old, String replacement) throws Exception {
        assertTrue(text.contains(old), old);
        write(file, text.replace(old, replacement));
    }

    private Object suppliedBy(String type) throws Throwable {
        return application.use(view -> view.get(type).get());
    }

    private Object resource() throws Throwable { return suppliedBy("user.User"); }

    private List<String> events() throws Throwable {
        return ((Collection<?>) suppliedBy("state.Events")).stream().map(String.class::cast).toList();
    }

    private void awaitEvents(List<String> expected) throws Throwable {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LIMIT_SECONDS);
        while (events().size() < expected.size() && System.nanoTime() < deadline) Thread.sleep(5);
        assertEquals(expected, events(), log::toString);
    }

    /** Waits for exactly these events and forgets them. */
    private void takeEvents(String... expected) throws Throwable {
        awaitEvents(List.of(expected));
        ((Collection<?>) suppliedBy("state.Events")).clear();
    }

    /** Forgets the events until now, and then closes each element to show which object it leads to. */
    private void assertClosings(List<?> elements, String... expected) throws Throwable {
        ((Collection<?>) suppliedBy("state.Events")).clear();
        for (Object element : elements) ((java.io.Closeable) element).close();
        takeEvents(expected);
    }

    private void assertResources(String reused, String opened, String removed) {
        assertEquals("provided resources: reused=[" + reused + "], opened=[" + opened + "], removed=[" + removed + "]",
                log.stream().filter(line -> line.startsWith("provided resources: ")).reduce((_, last) -> last).orElse(""));
    }

    @Test
    void resourceSurvivesTheRecreationOfItsModule() throws Throwable {
        start();
        Object resource = resource();
        Collection<?> events = (Collection<?>) suppliedBy("state.Events");

        edit("pool/Part.java", PART.formatted("pool"), "\"1\"", "\"2\"");
        reload("tier-2");
        assertResources("pool.Resources#stream", "", "");
        assertTrue(log.stream().noneMatch(line -> line.startsWith("recreated for ")), log::toString);
        edit("pool/Part.java", PART.formatted("pool").replace("\"1\"", "\"2\""), "close() {", "close() { int edited = 1;");
        reload("tier-1");
        edit("pool/Part.java", PART.formatted("pool"), "\"1\"", "\"3\"");
        reload("tier-2");
        assertSame(resource, resource());
        awaitEvents(List.of("open stream 11", "close pool 1", "close pool 2"));

        edit("pool/Resources.java", RESOURCES, "\"stream\"", "\"second\"");
        reload("tier-2");
        assertResources("", "pool.Resources#stream", "");
        assertNotSame(resource, resource());
        awaitClosings(3);
        assertTrue(log.contains("closed: [user.User, pool.Part, pool.Resources#stream]"), log::toString);
        application.end();
        assertEquals(List.of("open stream 11", "close pool 1", "close pool 2", "open second 11", "close user 1", "close pool 3",
                "close stream 11", "close user 1", "close pool 3", "close second 11"), List.copyOf(events));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "pool/Resources.java | \"stream\" | \"edited\"",
        "pool/Resources.java | \"nested\" | \"edited\"",
        "pool/Resources.java | return \" \" | return \"  \"",
        "conf/Settings.java | size * 2 | size * 3",
        "pool/Own.java | value * 2 | value * 3",
        "conf/Plain.java | ONE(1) | ONE(2)",
        "conf/Element.java | ONE(1) | ONE(2)",
        "conf/Maybe.java | ONE(1) | ONE(2)",
        "help/Help.java | \"a\" | \"ab\""})
    void changedCodeReplacesTheResource(String file, String old, String replacement) throws Throwable {
        write("app/App.java", "package app; @jolt.api.Service public class App { public App(user.User user) {} }");
        start();
        Object resource = resource();

        edit(file, Files.readString(source(file)), old, replacement);
        reload("tier-2");

        assertNotSame(resource, resource());
        assertResources("", "pool.Resources#stream", "");
        assertTrue(log.contains("recreated for replaced provided resources: [app, user]"), log::toString);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "pool/Resources.java | public final class | /* moved */ public final class | tier-1",
        "help/Help.java | return \"\" | return \"b\" | tier-1",
        "help/Help.java | CONSTANT | ADDED = \"\", CONSTANT | tier-2",
        "pool/Other.java | \"1\" | \"2\" | tier-2"})
    void otherCodeKeepsTheResource(String file, String old, String replacement, String outcome) throws Throwable {
        start();
        Object resource = resource();

        edit(file, Files.readString(source(file)), old, replacement.replace("/* moved */", "/* moved */\n\n"));
        reload(outcome);

        assertSame(resource, resource());
    }

    /** The files have the same name in two packages of one module. */
    @Test
    void fileWithTheSameNameInAnotherPackageKeepsTheResource() throws Throwable {
        String other = "package pool.inner; public class Resources { int version = 1; }";
        write("pool/inner/Resources.java", other);
        start();
        Object resource = resource();

        edit("pool/inner/Resources.java", other, "1", "2");
        reload("tier-2");

        assertSame(resource, resource());
    }

    /** The compiler lets only a class that is not public have a file with another name. */
    @Test
    void renamedFileKeepsTheResource() throws Throwable {
        start();
        Object resource = resource();
        String text = RESOURCES.replace("public final class", "final class");
        write("pool/Resources.java", text);
        reload("tier-2");
        assertNotSame(resource, resource());
        resource = resource();

        delete("pool/Resources.java");
        write("pool/Renamed.java", text);
        reload("tier-1");

        assertSame(resource, resource());
    }

    @ParameterizedTest
    @CsvSource({"pool.size=2, false", "pool.size=1, false", "other.value=2, true"})
    void onlySettingsThatTheResourceReadsReplaceIt(String setting, boolean kept) throws Throwable {
        start();
        Object resource = resource();

        Files.writeString(settingsFile(), setting + "\n");
        reload("tier-2");

        assertEquals(kept, resource == resource(), log::toString);
        if (kept) assertResources("pool.Resources#stream", "", "");
    }

    @Test
    void hiddenChangeOfASettingKeepsTheResource() throws Throwable {
        application = newEngine(EngineTest::byClassName,
                SettingSources.read(Map.of("pool.size", "1"), Map.of(), settingsFile()));
        start();
        Object resource = resource();

        Files.writeString(settingsFile(), "pool.size=2\n");
        edit("pool/Part.java", PART.formatted("pool"), "\"1\"", "\"2\"");
        reload("tier-2");

        assertSame(resource, resource());
        assertResources("pool.Resources#stream", "", "");
    }

    @Test
    void invalidSettingOpensNoResource() throws Throwable {
        start();
        Object resource = resource();

        Files.writeString(settingsFile(), "pool.size=many\n");
        edit("pool/Resources.java", RESOURCES, "\"stream\"", "\"second\"");
        reload("configuration-rejected");

        assertSame(resource, resource());
        assertEquals(List.of("open stream 11"), events());
    }

    /** The objects of the resources in the list have the same class. */
    @Test
    void referencesAndListsLeadToTheCurrentResources() throws Throwable {
        String two = """
                package two;
                import java.io.Closeable;
                public final class %1$s {
                    @jolt.api.Provides public static Closeable %2$s() { return state.Calls.open("%2$s"); }
                }
                """;
        write("two/First.java", two.formatted("First", "first"));
        write("two/Second.java", two.formatted("Second", "second"));
        write("two/Own.java", """
                package two;
                @jolt.api.Service public final class Own implements java.io.Closeable {
                    public void close() { state.Calls.add("close own"); }
                }
                """);
        write("two/Part.java", PART.formatted("two"));
        write("one/Part.java", PART.formatted("one"));
        write("one/One.java", """
                package one;
                public interface One { @jolt.api.Provides static Appendable text() { return new StringBuilder("one"); } }
                """);
        write("list/User.java", USER.formatted("list", "java.util.List<java.io.Closeable>"));
        write("single/User.java", USER.formatted("single", "Appendable"));
        write("direct/User.java", USER.formatted("direct", "@jolt.api.Direct Appendable"));
        write("state/Calls.java", CALLS);
        write("state/Events.java", EVENTS);
        application.initialize();
        List<?> list = (List<?>) suppliedBy("list.User");
        List<?> elements = List.copyOf(list);
        Object reference = suppliedBy("single.User");
        Object direct = suppliedBy("direct.User");
        takeEvents("open first", "open second");

        write("one/Part.java", PART.formatted("one").replace("\"1\"", "\"2\""));
        reload("tier-2");
        takeEvents("close one 1");
        assertTrue(log.stream().noneMatch(line -> line.startsWith("recreated for ")), log::toString);

        write("two/Part.java", PART.formatted("two").replace("\"1\"", "\"2\""));
        reload("tier-2");
        awaitClosings(2);
        assertEquals(elements, List.copyOf(list));
        assertClosings(list, "close first", "close own", "close second");

        write("two/Second.java", two.formatted("Second", "second").replace("(\"second", "(\"third"));
        write("one/One.java", """
                package one;
                public interface One { @jolt.api.Provides static Appendable text() { return new StringBuilder("two"); } }
                """);
        reload("tier-2");
        assertResources("two.First#first", "one.One#text, two.Second#second", "");
        assertTrue(log.contains("recreated for replaced provided resources: [direct]"), log::toString);
        assertEquals(elements, List.copyOf(list));
        assertSame(reference, suppliedBy("single.User"));
        assertEquals("two", reference.toString());
        assertEquals("one", direct.toString());
        assertEquals("two", suppliedBy("direct.User").toString());
        awaitClosings(3);
        assertClosings(list, "close first", "close own", "close third");

        delete("two/First.java");
        write("two/Added.java", two.formatted("Added", "added"));
        reload("tier-2");
        assertResources("one.One#text, two.Second#second", "two.Added#added", "two.First#first");
        awaitClosings(4);
        assertSame(elements.getLast(), list.getLast());
        assertClosings(list, "close added", "close own", "close third");

        for (String name : List.of("Added", "Own", "Part", "Second")) delete("two/" + name + ".java");
        write("moved/Second.java", two.formatted("Second", "second"));
        reload("tier-2");
        assertResources("one.One#text", "two.Second#second", "two.Added#added");
        awaitClosings(5);
        assertSame(elements.getLast(), list.getLast());
        assertClosings(list, "close second");

        delete("moved/Second.java");
        reload("tier-2");
        assertEquals(List.of(), list);
    }

    @Test
    void requestKeepsTheReplacedResourceOpen() throws Throwable {
        start();
        application.use(_ -> {
            edit("pool/Resources.java", RESOURCES, "\"stream\"", "\"second\"");
            reload("tier-2");
            Thread.sleep(100);
            assertEquals(List.of("open stream 11", "open second 11"), events());
            return null;
        });
        awaitEvents(List.of("open stream 11", "open second 11", "close user 1", "close pool 1", "close stream 11"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "throw new java.io.IOException(\"not opened\"); | not opened | false",
        "return null; | the resource pool.Resources#stream is null; a @Provides method must return an object | false",
        "return new CheckedInputStream(state.Calls.open(\"rejected\"), null) {}; | the resource pool.Resources#stream has the"
                + " application class pool.Resources$1; return an object of a class of the JDK or a library, or a"
                + " jolt.cache.Cache | true"})
    void unusableResultKeepsTheRunningResource(String body, String reason, boolean opened) throws Throwable {
        start();
        Object resource = resource();

        write("pool/Resources.java", METHOD.formatted(body));
        reload("reload-error");

        assertRejectedFor(reason);
        assertSame(resource, resource());
        assertEquals(opened ? List.of("open stream 11", "open rejected", "close rejected") : List.of("open stream 11"), events());
    }

    @Test
    void objectOfTheRunningVersionCannotBeReturnedAgain() throws Throwable {
        start();
        write("help/Help.java", """
                package help;
                public final class Help { public static final java.util.zip.CheckedInputStream stream = state.Calls.open("shared"); }
                """);
        write("pool/Resources.java", METHOD.formatted("return help.Help.stream;"));
        reload("tier-2");
        Object resource = resource();
        takeEvents("open stream 11", "open shared", "close user 1", "close pool 1", "close stream 11");

        write("pool/Resources.java", METHOD.formatted("int edited = 1; return help.Help.stream;"));
        reload("reload-error");

        assertRejectedFor("the resources pool.Resources#stream and pool.Resources#stream are the same object, which Jolt would"
                + " close twice; a @Provides method must open a new one at each call");
        assertSame(resource, resource());
        assertEquals(List.of(), events());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rejectedCandidateClosesOnlyWhatItOpened(boolean replaced) throws Throwable {
        start();
        Object resource = resource();
        String failing = "package pool; @jolt.api.Service public class Failing { public Failing(Part part) { throw new IllegalStateException(\"failed\"); } }";

        write("pool/Failing.java", failing);
        if (replaced) edit("pool/Resources.java", RESOURCES, "\"stream\"", "\"second\"");
        reload("reload-error");
        assertRejectedFor("failed");
        assertEquals(replaced ? List.of("open stream 11", "open second 11", "close pool 1", "close second 11")
                : List.of("open stream 11", "close pool 1"), events());
        assertSame(resource, resource());

        delete("pool/Failing.java");
        write("pool/Resources.java", RESOURCES);
        edit("pool/Part.java", PART.formatted("pool"), "\"1\"", "\"2\"");
        reload("tier-2");
        assertSame(resource, resource());
    }

    @Test
    void sharedObjectThatIsNotClosedCanBeReturnedAgain() throws Throwable {
        String clock = "package time; public class Times { @jolt.api.Provides public static java.time.Clock clock() { return java.time.Clock.systemUTC(); } }";
        write("time/Times.java", clock);
        application.initialize();

        write("time/Times.java", clock.replace("return", "int edited = 1; return"));
        reload("tier-2");

        assertResources("", "time.Times#clock", "");
    }

    @Test
    void sameObjectOfTwoResourcesIsClosedOnce() throws Throwable {
        start();
        write("twice/Twice.java", """
                package twice;
                public final class Twice {
                    private static final java.util.zip.CheckedInputStream SHARED = state.Calls.open("shared");
                    @jolt.api.Provides public static java.io.Closeable a() { return SHARED; }
                    @jolt.api.Provides public static java.io.InputStream b() { return SHARED; }
                }
                """);
        reload("reload-error");

        assertRejectedFor("the resources twice.Twice#a and twice.Twice#b are the same object");
        assertEquals(List.of("open stream 11", "open shared", "close shared"), events());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void removedOrMovedResourceIsClosed(boolean moved) throws Throwable {
        start();
        Object resource = resource();

        for (String name : List.of("Resources", "Part", "Other")) delete("pool/" + name + ".java");
        if (!moved) delete("pool/Own.java");
        if (moved) Files.move(source("pool"), source("renamed"));
        if (moved) write("renamed/Resources.java", RESOURCES);
        else delete("user/User.java");
        reload("tier-2");

        awaitClosings(1);
        assertEquals(1, Collections.frequency(events(), "close stream 11"), log::toString);
        if (moved) assertNotSame(resource, resource());
        assertResources("", moved ? "pool.Resources#stream" : "", moved ? "" : "pool.Resources#stream");
    }

    @Test
    void editThatDoesNotCompileKeepsTheResource() throws Throwable {
        start();
        Object resource = resource();

        edit("pool/Resources.java", RESOURCES, "return state", "return missing");
        edit("user/User.java", USER.formatted("user", STREAM), "\"1\"", "\"2\"");
        reload("tier-2");

        assertTrue(log.stream().anyMatch(line -> line.startsWith("pending: [pool]")), log::toString);
        assertSame(resource, resource());
    }

    @Test
    void reusedResourceDoesNotKeepTheClassloaderOfItsModule() throws Throwable {
        write("pool/Resources.java", "package pool; public class Resources { @jolt.api.Provides public static StringBuilder text() { return new StringBuilder(); } }");
        String loader = """
                package pool;
                @jolt.api.Service public class Loader implements java.util.function.Supplier<ClassLoader> {
                    private final int version = 1;
                    public ClassLoader get() { return getClass().getClassLoader(); }
                }
                """;
        write("pool/Loader.java", loader);
        application.initialize();
        WeakReference<ClassLoader> replaced =
                application.use(view -> new WeakReference<>((ClassLoader) view.get("pool.Loader").get()));

        write("pool/Loader.java", loader.replace("= 1", "= 2"));
        reload("tier-2");

        assertResources("pool.Resources#text", "", "");
        awaitRelease(replaced);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "java.io.FilterInputStream | no bean of type java.io.FilterInputStream required by bad.User; declare a @Provides method with"
                + " exactly this result type",
        "java.io.Closeable | no bean implements java.io.Closeable required by bad.User; declare a @Provides method with exactly this"
                + " result type",
        "String | no bean of type java.lang.String required by bad.User; a setting belongs in a record with @Config",
        "java.util.concurrent.TimeUnit | no bean of type java.util.concurrent.TimeUnit required by bad.User; a setting belongs"
                + " in a record with @Config",
        "conf.Plain | no bean of type conf.Plain required by bad.User; a setting belongs in a record with @Config",
        "java.util.Optional<String> | no bean of type java.util.Optional<java.lang.String> required by bad.User; a setting belongs in a record"
                + " with @Config",
        "StringBuilder | several resources have the type java.lang.StringBuilder required by bad.User: bad.Texts#a, bad.Texts#b;"
                + " give them different result types or keep only one",
        "java.util.concurrent.atomic.AtomicReference<String> | no bean of type"
                + " java.util.concurrent.atomic.AtomicReference<java.lang.String> required by bad.User; declare a @Provides method with"
                + " exactly this result type",
        "java.util.function.Supplier<String> | no bean implements java.util.function.Supplier<java.lang.String> required by"
                + " bad.User; declare a @Provides method with exactly this result type",
        "ThreadLocal<String> | several resources have the type java.lang.ThreadLocal<java.lang.String> required by bad.User:"
                + " bad.Texts#d, bad.Texts#e; give them different result types or keep only one",
        "Appendable | several beans implement java.lang.Appendable required by bad.User: bad.Own, bad.Texts#c"})
    void unresolvedParameterIsReported(String type, String reason) throws Throwable {
        start();
        write("bad/Texts.java", """
                package bad;
                public class Texts {
                    @jolt.api.Provides public static StringBuilder b() { return new StringBuilder(); }
                    @jolt.api.Provides public static StringBuilder a() { return new StringBuilder(); }
                    @jolt.api.Provides public static Appendable c() { return new StringBuilder(); }
                    @jolt.api.Provides public static ThreadLocal<String> d() { return new ThreadLocal<>(); }
                    @jolt.api.Provides public static ThreadLocal<String> e() { return new ThreadLocal<>(); }
                    @jolt.api.Provides public static java.util.concurrent.atomic.AtomicReference<Integer> f() {
                        return new java.util.concurrent.atomic.AtomicReference<>();
                    }
                    @jolt.api.Provides public static java.util.function.Supplier<Integer> g() { return () -> 1; }
                }
                """);
        write("bad/Own.java", """
                package bad;
                @jolt.api.Service public class Own implements Appendable {
                    public Appendable append(CharSequence text) { return this; }
                    public Appendable append(CharSequence text, int start, int end) { return this; }
                    public Appendable append(char text) { return this; }
                }
                """);
        write("bad/User.java", USER.formatted("bad", type));
        reload("wiring-rejected");

        assertWiringRejected(log, "User.java:5", reason);
    }
}
