package jolt;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.spi.ToolProvider;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Builds releases, with the command or in this process, and starts each one in its own process. */
@Execution(ExecutionMode.CONCURRENT)
class ReleaseTest {
    private static final Path DEMO = Path.of("examples/visitors").toAbsolutePath();

    /** The packages of the demo and the framework, and the generated main class. */
    private static final Set<String> PACKAGES_IN_THE_DEMO = Set.of("com/example/visitors/greeting",
            "com/example/visitors/state", "com/example/visitors/web", "jolt/application", "jolt/api", "jolt/cache",
            "jolt/config", "jolt/http", "jolt/json", "jolt/launch", "jolt/lifecycle", "jolt/spi", "jolt/web", "jolt/web/runtime", "jolt/web/spi");

    /**
     * The lower module uses objects of upper ones. By class name, the list has another order than the creation, and the
     * package {@code Process.jobs} starts with the name of a class that Java imports everywhere.
     */
    private static final Map<String, String> WIRING = Map.of(
            "base/Port.java", "package base; public interface Port { String name(); }",
            "base/Task.java", "package base; public interface Task { String name(); }",
            "base/Hidden.java", "package base; interface Hidden {}",
            "base/First.java", """
                    package base;
                    @jolt.api.Service public class First implements Task, AutoCloseable {
                        public void close() {}
                        public First(Second second, Hidden hidden) throws java.io.IOException {
                            System.out.println("created First with " + second.name());
                        }
                        public String name() { return "first"; }
                    }
                    """,
            "base/Second.java", """
                    package base;
                    @jolt.api.Service public class Second implements Task, AutoCloseable {
                        public void close() {}
                        public Second() { System.out.println("created Second"); }
                        public String name() { return "second"; }
                    }
                    """,
            "base/Outer.java", """
                    package base;
                    class Outer {
                        @jolt.api.Service public static class Nested implements Hidden, AutoCloseable {
                            public void close() {}
                            public Nested() { System.out.println("created Nested"); }
                        }
                    }
                    """,
            "base/User.java", """
                    package base;
                    import java.util.List;
                    @jolt.api.Service public class User implements AutoCloseable {
                        public void close() {}
                        public User(Port port, @jolt.api.Direct Port direct, List<Task> tasks) {
                            System.out.println("created User with " + port.name() + " " + direct.name() + " "
                                    + tasks.stream().map(Task::name).toList() + " " + tasks.contains(null)
                                    + " " + tasks.indexOf(null));
                            try {
                                tasks.add(null);
                                System.out.println("created a modifiable list");
                            } catch (UnsupportedOperationException expected) {}
                            System.out.println("same object: " + (port == direct));
                        }
                    }
                    """,
            "jobs/Jobs.java", """
                    package Process.jobs;
                    @jolt.api.Service public class Jobs implements base.Port, AutoCloseable {
                        public void close() {}
                        public Jobs() { System.out.println("created Jobs"); }
                        public String name() { return "jobs"; }
                    }
                    """,
            "top/module-info.java", "module top { requires jolt; requires base; requires money; }",
            "top/Top.java", """
                    package top;
                    import java.util.List;
                    import jolt.json.JsonCodec;
                    import money.Order;
                    @jolt.api.Service public class Top implements AutoCloseable {
                        public void close() {}
                        public Top(JsonCodec<Order> order, base.User user, JsonCodec<List<Order>> orders) {
                            Order read = order.read("{\\"price\\":{\\"cents\\":5}}");
                            System.out.println("created Top with " + orders.write(List.of(read, read)));
                        }
                    }
                    """);

    /** The records that the module {@code top} converts. The generated classes also use the hidden one. */
    private static final Map<String, String> RECORDS = Map.of(
            "money/module-info.java", "module money { requires jolt; exports money; }",
            "money/Order.java", "package money; public record Order(money.hidden.Price price) {}",
            "money/hidden/Price.java", "package money.hidden; public record Price(int cents) {}");

    private static final List<String> CREATED = List.of("created Nested", "created Second", "created Jobs",
            "created First with second", "created User with jobs jobs [first, second] false -1", "created Top with [{\"price\":{\"cents\":5}},{\"price\":{\"cents\":5}}]");

    @TempDir
    private Path directory;

    @Test
    void objectsAreConnectedAsInDevelopment() throws Exception {
        Path source = directory.resolve("source");
        Map<String, String> sources = new HashMap<>(WIRING);
        sources.putAll(RECORDS);
        Path jar = JavaProcess.build(directory, sources);

        try (JavaProcess release = JavaProcess.start(directory, "invalid", List.of("-jar", jar.toString()))) {
            assertEquals(0, release.status(), release::log);
            assertEquals(CREATED, linesWith("created ", release));
            assertEquals(List.of("same object: true"), linesWith("same object", release));
            assertEquals("[jolt] closed: [top.Top, base.User, base.First, Process.jobs.Jobs, base.Second, base.Outer$Nested]\n",
                    release.errors());
        }
        try (JavaProcess development = JavaProcess.start(directory, "0",
                List.of("-cp", JavaProcess.framework().toString(), "jolt.DevLoop", source.toString()))) {
            development.await("sources match the running application");
            assertEquals(CREATED, linesWith("created ", development));
            assertEquals(List.of("same object: false"), linesWith("same object", development));
        }
    }

    @Test
    void demoIsReproducibleAndCompleteAndServesItsRoutes() throws Exception {
        Path first = copyOfTheDemo("first");
        Path second = copyOfTheDemo("second/below");
        runRelease(first, List.of("-Duser.timezone=Asia/Tokyo"), "source", "app.jar");
        Path other = second.resolve("new/target/app.jar");
        runRelease(directory, List.of("-Duser.timezone=America/New_York"), second.resolve("source").toString(),
                other.toString());

        Path jar = first.resolve("app.jar");
        assertArrayEquals(Files.readAllBytes(jar), Files.readAllBytes(other));
        assertEquals(Set.of("app-source", "app.jar", "source"), filesIn(first));
        assertEquals(Set.of("app-source", "app.jar"), filesIn(other.getParent()));
        assertEquals(Files.getPosixFilePermissions(Files.createFile(directory.resolve("ordinary"))),
                Files.getPosixFilePermissions(jar));
        assertContent(jar);
        assertNoMissingClass(jar);
        try (JavaProcess process = JavaProcess.start(directory, "0", List.of("-jar", jar.toString()));
             HttpClient client = HttpClient.newHttpClient()) {
            process.await("[jolt] HTTP ready at ");
            HttpResponse<String> response = client.send(process.request("/api/echo")
                    .header("Content-Type", "application/json").header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"message\":\"Ada\"}")).build(), BodyHandlers.ofString());
            assertEquals(201, response.statusCode());
            assertEquals("[{\"method\":\"POST\",\"message\":\"Ada\",\"bytes\":17,\"calls\":1}]", response.body());
            assertEquals(List.of("set", "add"), response.headers().allValues("X-Jolt-Echo"));
            assertEquals(List.of("application/json; charset=utf-8"), response.headers().allValues("Content-Type"));
        }
    }

    private static void assertContent(Path jar) throws IOException {
        try (ZipFile content = new ZipFile(jar.toFile())) {
            List<? extends ZipEntry> entries = content.stream().toList();
            assertEquals("META-INF/MANIFEST.MF", entries.getFirst().getName());
            assertEquals("Manifest-Version: 1.0\r\nMain-Class: jolt.application.Main\r\n\r\n",
                    new String(content.getInputStream(entries.getFirst()).readAllBytes()));
            List<String> names = entries.stream().skip(1).map(ZipEntry::getName).toList();
            assertEquals(names.stream().sorted().toList(), names);
            assertEquals(List.of("com/example/visitors/web/dashboard.html"), names.stream().filter(name -> !name.endsWith(".class")).toList());
            List<String> classes = names.stream().filter(name -> name.endsWith(".class")).toList();
            assertEquals(PACKAGES_IN_THE_DEMO, classes.stream()
                    .map(name -> name.substring(0, name.lastIndexOf('/'))).collect(Collectors.toSet()));
            assertEquals(List.of("jolt/application/Main.class"),
                    classes.stream().filter(name -> name.startsWith("jolt/application/")).toList());
            assertEquals(Set.of(LocalDateTime.of(2000, 1, 1, 0, 0)),
                    entries.stream().map(ZipEntry::getTimeLocal).collect(Collectors.toSet()));
        }
    }

    private static void assertNoMissingClass(Path jar) {
        StringWriter missing = new StringWriter();
        PrintWriter output = new PrintWriter(missing);
        int status = ToolProvider.findFirst("jdeps").orElseThrow().run(output, output, "--missing-deps", jar.toString());
        assertEquals(0, status, missing::toString);
        assertEquals("", missing.toString());
    }

    /** A codec of the application converts the answers. */
    @Test
    void requestsRunConcurrently() throws Exception {
        Path jar = JavaProcess.build(directory, Map.of("base/Level.java", "package base; public enum Level { LOW, HIGH }", "web/Web.java", """
                package web;
                import java.util.*;
                import java.util.concurrent.*;
                import jolt.web.*;
                @Controller @Produces(Web.Words.class) public class Web {
                    @jolt.api.Service public static class Words implements BodyCodec {
                        public String mediaType() { return "text/words; charset=utf-8"; }
                        public Object decode(byte[] body, String mediaType, java.lang.reflect.Type type) { return null; }
                        public byte[] encode(Object body, String mediaType, java.lang.reflect.Type type) {
                            return (body + " " + mediaType + " " + type).getBytes();
                        }
                    }
                    private final CyclicBarrier barrier = new CyclicBarrier(2);
                    @Get("/{number}") public HttpResponse<List<String>> meet(@PathValue("number") int number,
                            @QueryValue("level") base.Level level, @HeaderValue("X-Name") String name,
                            @CookieValue("size") Optional<Integer> size) throws Exception {
                        barrier.await(10, TimeUnit.SECONDS);
                        return HttpResponse.ok(List.of("" + number, "" + level, name, "" + size));
                    }
                }
                """));

        try (JavaProcess process = JavaProcess.start(directory, "0", List.of("-jar", jar.toString()));
             HttpClient client = HttpClient.newHttpClient()) {
            process.await("HTTP ready at ");
            var first = client.sendAsync(process.request("/1?level=HIGH").header("Accept", "text/words")
                    .header("X-Name", "a").header("Cookie", "size=3").build(), BodyHandlers.ofString());
            var second = client.sendAsync(process.request("/2?level=LOW").header("X-Name", "b").build(), BodyHandlers.ofString());
            String type = " text/words; charset=utf-8 java.util.List<java.lang.String>";
            assertEquals("[1, HIGH, a, Optional[3]]" + type, first.get().body(), process::log);
            assertEquals("[2, LOW, b, Optional.empty]" + type, second.get().body(), process::log);
            assertEquals(List.of("text/words; charset=utf-8"), first.get().headers().allValues("Content-Type"));
        }
    }

    /** The thread and the hook would keep the process alive after an ordinary end or exit. */
    @Test
    void failedStartEndsTheProcess() throws Exception {
        Path jar = JavaProcess.build(directory, Map.of(
                "state/A.java", """
                        package state;
                        @jolt.api.Service public class A implements AutoCloseable {
                            public void close() {}
                            public A() {
                                new Thread(() -> { while (true) java.util.concurrent.locks.LockSupport.park(); }).start();
                                Runtime.getRuntime().addShutdownHook(new Thread(() -> { while (true) java.util.concurrent.locks.LockSupport.park(); }));
                            }
                        }
                        """,
                "state/B.java", """
                        package state;
                        @jolt.api.Service public class B {
                            static final int VALUE = Integer.parseInt("not a number");
                            public B(A a) {}
                        }
                        """,
                "state/C.java", """
                        package state;
                        @jolt.api.Service public class C {
                            public C(B b) { System.out.println("created C"); }
                        }
                        """));

        try (JavaProcess process = JavaProcess.start(directory, "0", List.of("-jar", jar.toString()))) {
            assertEquals(1, process.status(), process::log);
            assertTrue(process.errors().contains("java.lang.ExceptionInInitializerError"), process::log);
            assertTrue(process.errors().contains("java.lang.NumberFormatException: For input string: \"not a number\""),
                    process::log);
            assertTrue(process.errors().endsWith("\n[jolt] closed: [state.A]\n"), process::log);
            assertEquals("", process.output());
        }
    }

    /** The module of the consumer does not know that of the resources. */
    @Test
    void resourcesAreInjectedAndClosedLast() throws Exception {
        Path jar = JavaProcess.build(directory, Map.of(
                "pool/Resources.java", """
                        package pool;
                        import java.util.concurrent.*;
                        import jolt.api.*;
                        public class Resources {
                            @Config("pool") public record Settings(@Default("3") int size) {}
                            @Provides public static ThreadPoolExecutor workers(Settings settings) {
                                System.out.println("opened workers " + settings.size());
                                return new ThreadPoolExecutor(settings.size(), 9, 1, TimeUnit.SECONDS, new SynchronousQueue<>());
                            }
                            @Provides public static AutoCloseable stream() {
                                System.out.println("opened stream");
                                return java.io.InputStream.nullInputStream();
                            }
                            @Provides public static ConcurrentHashMap<String, String> texts() {
                                return new ConcurrentHashMap<>(java.util.Map.of("a", "class"));
                            }
                            @Provides public static jolt.cache.Cache<String, String> cache() {
                                return new jolt.cache.Cache<>(1, java.time.Duration.ofDays(1));
                            }
                            @Provides public static ConcurrentHashMap<String, Integer> numbers() { return new ConcurrentHashMap<>(); }
                            @Provides public static ConcurrentMap<String, String> shared() {
                                return new ConcurrentHashMap<>(java.util.Map.of("a", "interface"));
                            }
                        }
                        """,
                "app/User.java", """
                        package app;
                        import java.util.List;
                        import java.util.concurrent.*;
                        @jolt.api.Service public class User implements AutoCloseable {
                            public User(ThreadPoolExecutor workers, @jolt.api.Direct Runnable direct, List<Runnable> all,
                                        Runnable reference, ConcurrentHashMap<String, String> texts,
                                        ConcurrentMap<String, String> shared, jolt.cache.Cache<String, String> cache) {
                                System.out.println(texts.get("a") + " " + shared.get("a") + " " + cache.get("b", key -> key));
                                System.out.println("created User " + workers.getCorePoolSize() + " " + all.size() + " "
                                        + direct.getClass().getName() + " " + (reference == direct));
                            }
                            public void close() {}
                        }
                        """,
                "app/Task.java", """
                        package app;
                        public interface Task {
                            @jolt.api.Provides static Runnable task() {
                                System.out.println("opened task");
                                return new java.util.concurrent.FutureTask<>(() -> null);
                            }
                        }
                        """));

        try (JavaProcess process = JavaProcess.start(directory, "0", List.of("-jar", jar.toString()))) {
            assertEquals(0, process.status(), process::log);
            assertEquals("""
                    opened task
                    opened workers 3
                    opened stream
                    class interface b
                    created User 3 1 java.util.concurrent.FutureTask true
                    """, process.output());
            assertEquals("[jolt] closed: [app.User, pool.Resources#stream, pool.Resources#workers]\n", process.errors());
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "throw new java.io.IOException(\"no pool\"); | java.io.IOException: no pool",
            "return null; | java.lang.NullPointerException: the resource state.Resources#second is null; a @Provides method must"
                    + " return an object"})
    void resourceThatCannotBeOpenedEndsTheStart(String body, String reason) throws Exception {
        Path jar = JavaProcess.build(directory, Map.of("state/Resources.java", """
                package state;
                import java.io.*;
                public class Resources {
                    @jolt.api.Provides public static InputStream first() { return InputStream.nullInputStream(); }
                    @jolt.api.Provides public static Reader second() throws IOException { %s }
                }
                """.formatted(body)));

        try (JavaProcess process = JavaProcess.start(directory, "0", List.of("-jar", jar.toString()))) {
            assertEquals(1, process.status(), process::log);
            assertTrue(process.errors().contains(reason + "\n"), process::log);
            assertTrue(process.errors().endsWith("\n[jolt] closed: [state.Resources#first]\n"), process::log);
        }
    }

    @Test
    void failureThatCannotDescribeItselfEndsTheProcess() throws Exception {
        Path jar = JavaProcess.build(directory, Map.of("state/Store.java", """
                package state;
                @jolt.api.Service public class Store {
                    public static class Broken extends RuntimeException {
                        @Override public String toString() { throw this; }
                    }
                    public Store() { throw new Broken(); }
                }
                """));

        try (JavaProcess process = JavaProcess.start(directory, "0", List.of("-jar", jar.toString()))) {
            assertEquals(1, process.status(), process::log);
            assertTrue(process.errors().contains("state.Store$Broken"), process::log);
        }
    }

    @Test
    void duplicateRouteStopsTheStart() throws Exception {
        String controller = """
                package %1$s;
                import jolt.web.*;
                @Controller public class Page {
                    @Get("/") public HttpResponse<byte[]> get() { return HttpResponse.text(200, "%1$s"); }
                }
                """;
        Path jar = JavaProcess.build(directory, Map.of(
                "one/Page.java", controller.formatted("one"), "two/Page.java", controller.formatted("two")));

        try (JavaProcess process = JavaProcess.start(directory, "0", List.of("-jar", jar.toString()))) {
            assertEquals(1, process.status(), process::log);
            assertTrue(process.errors().contains("duplicate route GET / in one and two"), process::log);
            assertFalse(process.output().contains("HTTP ready"), process::log);
        }
    }

    /** A release does not contain the package that the first module uses. */
    @Test
    void errorsOfAllIndependentModulesAreReported() throws Exception {
        Path source = JavaProcess.writeSources(directory, Map.of(
                "alone/Page.java", "package alone;\nclass Page { jolt.model.ModuleModel model; }",
                "lower/Store.java", "package lower;\npublic class Store { Missing missing; }",
                "upper/User.java", "package upper;\nimport lower.Store;\nclass User { Absent absent; Store store; }"));
        Path target = Files.createDirectory(directory.resolve("target"));
        Files.writeString(target.resolve("app.jar"), "previous");

        try (JavaProcess process = release(directory, List.of(), source.toString(), "target/app.jar")) {
            assertEquals(1, process.status(), process::log);
            assertTrue(process.errors().contains("compile error [alone] "), process::log);
            assertTrue(process.errors().contains("alone/Page.java:2: error: "), process::log);
            assertTrue(process.errors().contains("compile error [lower] "), process::log);
            assertFalse(process.errors().contains("upper"), process::log);
            assertFalse(process.errors().contains("\tat "), process::log);
            assertEquals("", process.output());
        }
        assertEquals("previous", Files.readString(target.resolve("app.jar")));
        assertEquals(Set.of("app.jar"), filesIn(target));
    }

    @Test
    void wrongArgumentsShowTheUsage() throws Exception {
        for (List<String> arguments : List.of(List.of("source"), List.of("", "app.jar"))) {
            try (JavaProcess process = release(directory, List.of(), arguments.toArray(String[]::new))) {
                assertEquals(1, process.status(), process::log);
                assertEquals("usage: jolt.Release <source root> <file.jar>\n", process.errors());
            }
        }
        assertEquals(Set.of(), filesIn(directory));
    }

    /** Copies the demo to the directory {@code source} below a new one. */
    private Path copyOfTheDemo(String name) throws IOException {
        Path copy = directory.resolve(name);
        try (Stream<Path> files = Files.walk(DEMO)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                Path target = copy.resolve("source").resolve(DEMO.relativize(file).toString());
                Files.createDirectories(target.getParent());
                Files.copy(file, target);
            }
        }
        return copy;
    }

    private static void runRelease(Path working, List<String> options, String... arguments) throws Exception {
        try (JavaProcess process = release(working, options, arguments)) {
            assertEquals(0, process.status(), process::log);
        }
    }

    private static JavaProcess release(Path working, List<String> options, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(options);
        command.addAll(List.of("-cp", JavaProcess.framework().toString(), "jolt.Release"));
        command.addAll(List.of(arguments));
        return JavaProcess.start(working, "0", command);
    }

    private static List<String> linesWith(String start, JavaProcess process) {
        return process.output().lines().filter(line -> line.startsWith(start)).toList();
    }

    private static Set<String> filesIn(Path directory) throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            return files.map(file -> file.getFileName().toString()).collect(Collectors.toCollection(TreeSet::new));
        }
    }
}
