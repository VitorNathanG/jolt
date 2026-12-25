package jolt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import jolt.library.FixedAnswerServer;
import jolt.library.LibraryBuilder;
import jolt.library.LibraryBuilder.Library;
import jolt.source.ModuleFiles;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

/** Runs an application with libraries as its own process. */
@Execution(ExecutionMode.CONCURRENT)
class LibraryApplicationTest {
    private static final String SOURCE = """
            package base;
            public class Source implements javax.sql.DataSource {
                public String name() { return "source"; }
                public java.sql.Connection getConnection() { return null; }
                public java.sql.Connection getConnection(String user, String password) { return null; }
                public java.io.PrintWriter getLogWriter() { return null; }
                public void setLogWriter(java.io.PrintWriter writer) {}
                public void setLoginTimeout(int seconds) {}
                public int getLoginTimeout() { return 7; }
                public java.util.logging.Logger getParentLogger() { return null; }
                public <T> T unwrap(Class<T> type) { return null; }
                public boolean isWrapperFor(Class<?> type) { return false; }
            }
            """;

    private static final String DRIVER = """
            package driver;
            import java.sql.*;
            public class AcmeDriver implements Driver {
                static {
                    try { DriverManager.registerDriver(new AcmeDriver()); } catch (SQLException e) { throw new AssertionError(e); }
                }
                public Connection connect(String url, java.util.Properties properties) { return null; }
                public boolean acceptsURL(String url) { return url.startsWith("jdbc:acme:"); }
                public DriverPropertyInfo[] getPropertyInfo(String url, java.util.Properties properties) { return null; }
                public int getMajorVersion() { return 1; }
                public int getMinorVersion() { return 0; }
                public boolean jdbcCompliant() { return false; }
                public java.util.logging.Logger getParentLogger() { return null; }
            }
            """;

    private static final String VERSION = """
            package driver;
            import java.util.Optional;
            public record Version(int major, Optional<Integer> before) {
                public Version(int major, int before) { this(major, Optional.of(before)); }
            }
            """;

    private static final String PLUGIN = """
            package driver;
            public class Noisy implements com.sun.source.util.Plugin {
                public String getName() { return "noisy"; }
                public boolean autoStart() { return true; }
                public void init(com.sun.source.util.JavacTask task, String... arguments) {
                    System.out.println("the plugin runs");
                }
            }
            """;

    private static final Map<String, String> SOURCES = Map.of(
            "state/Store.java", """
                    package state;
                    public class Store extends driver.Pooled {}
                    """,
            "state/Greeter.java", """
                    package state;
                    @jolt.api.Service
                    public final class Greeter implements driver.Greeting {
                        public String first() { return "first"; }
                        public String second() { return "second"; }
                    }
                    """,
            "state/Resources.java", """
                    package state;
                    public final class Resources {
                        @jolt.api.Provides public static javax.sql.DataSource source() { return new driver.Pooled(); }
                        @jolt.api.Provides public static driver.Pooled pool() { return new driver.Pooled(); }
                        @jolt.api.Provides public static base.Named named() { return new base.ZFirst(); }
                    }
                    """,
            "web/module-info.java", "module web { requires jolt; requires state; requires java.sql; requires jdk.compiler; "
                    + "uses base.Named; uses com.sun.source.util.Plugin; }",
            "web/Page.java", """
                    package web;
                    import java.util.ServiceLoader;
                    import java.util.stream.Collectors;
                    import jolt.web.*;
                    @Controller
                    public final class Page {
                        private final driver.Greeting greeting;
                        private final javax.sql.DataSource source;
                        private final String resources;
                        private final jolt.json.JsonCodec<driver.Version> versions;
                        public Page(driver.Greeting greeting, javax.sql.DataSource source, driver.Pooled pool,
                                    jolt.json.JsonCodec<driver.Version> versions,
                                    @jolt.api.Direct base.Named named) {
                            this.greeting = greeting;
                            this.source = source;
                            this.versions = versions;
                            this.resources = System.identityHashCode(pool) + " " + System.identityHashCode(named);
                        }
                        @Get("/resources") public HttpResponse<byte[]> resources() { return HttpResponse.text(200, resources); }
                        @Get("/names") public HttpResponse<byte[]> names() throws Exception {
                            StringBuilder texts = new StringBuilder();
                            for (java.net.URL found : java.util.Collections.list(Page.class.getClassLoader().getResources("base/name.txt")))
                                try (var content = found.openStream()) { texts.append(new String(content.readAllBytes())).append(' '); }
                            try (var first = Page.class.getResourceAsStream("/base/name.txt");
                                 var special = Page.class.getResourceAsStream("/state/NAME")) {
                                return HttpResponse.text(200, texts + new String(first.readAllBytes()) + " " + new String(special.readAllBytes()));
                            }
                        }
                        @Get("/") public HttpResponse<byte[]> index() throws Exception {
                            String names = ServiceLoader.load(base.Named.class).stream()
                                    .map(found -> found.type().getSimpleName()).collect(Collectors.joining(","));
                            long plugins = ServiceLoader.load(com.sun.source.util.Plugin.class).stream().count();
                            return HttpResponse.text(200, String.join(" ", new state.Store().name(), greeting.first(),
                                    greeting.second(), names, "plugins=" + plugins, "timeout=" + source.getLoginTimeout(),
                                    java.sql.DriverManager.getDriver("jdbc:acme:x").getClass().getName(),
                                    versions.write(new driver.Version(2, versions.read("{\\"major\\":1}").major()))));
                        }
                    }
                    """.replace("/state/NAME", "/state/" + nameOutsideOfAscii("größe.txt", "size.txt")));

    /** Java cannot use other letters in the names of files if the locale has only ASCII. */
    private static String nameOutsideOfAscii(String name, String replacement) {
        return System.getProperty("sun.jnu.encoding").equals("UTF-8") ? name : replacement;
    }

    /** The first file is that of the module, which hides those of the libraries. */
    private static final String NAMES = "module zbase driver module special";

    /** What a request for the page returns. */
    private static final String PAGE = "source first second ZFirst,AFirst plugins=1 timeout=7 driver.AcmeDriver"
            + " {\"major\":2,\"before\":1}";

    @TempDir
    private Path directory;

    @Test
    void modulesUseLibrariesInDevelopment() throws Exception {
        writeLibraries();
        try (JavaProcess process = JavaProcess.startApplication(directory, false, SOURCES, Map.of("JOLT_HTTP_PORT", "0"),
                "-javaagent:" + JavaProcess.framework(), "-Duser.home=" + directory.resolve("home"));
             HttpClient client = HttpClient.newHttpClient()) {
            process.await("sources match the running application");

            assertEquals(PAGE, process.get(client, "/"), process::log);
            assertEquals(NAMES, process.get(client, "/names"), process::log);

            String resources = process.get(client, "/resources");
            Path source = ModuleFiles.source(directory.resolve("source"), "web/Page.java");
            Files.writeString(source, Files.readString(source).replace("String resources;", "String resources; int added;"));
            process.await("dropped=[web]");
            assertEquals(resources, process.get(client, "/resources"), process::log);

            Files.writeString(directory.resolve("source/libraries.txt"), "# none");
            process.await("libraries.txt changed; restart to apply it");
            assertFalse(process.log().contains("the plugin runs"), process::log);
        }
    }

    /** The names need escapes in an address. The JAR and the directory are moved, and only the JAR gets another name. */
    @Test
    void releaseUsesItsOwnCopiesOfTheLibraries() throws Exception {
        List<Library> libraries = writeLibraries();
        Files.setPosixFilePermissions(libraries.getFirst().jar(), PosixFilePermissions.fromString("rw-------"));
        String name = nameOutsideOfAscii("my café #1%", "my app #1%");
        Path target = directory.resolve("target").resolve(name + ".jar");
        try (JavaProcess build = JavaProcess.start(directory, Map.of(), List.of("-Duser.home=" + directory.resolve("home"), "-cp",
                JavaProcess.framework().toString(), "jolt.Release", JavaProcess.writeSources(directory, SOURCES).toString(),
                target.toString()))) {
            assertEquals(0, build.status(), build::log);
        }
        Files.move(directory.resolve("home"), directory.resolve("unused"));
        Path moved = Files.createDirectories(directory.resolve("moved to"));
        Path jar = Files.move(target, moved.resolve("renamed.jar"));
        Path copies = Files.move(target.resolveSibling(name + "-libraries"), moved.resolve(name + "-libraries"));
        List<Path> files = libraries.stream().map(library -> copies.resolve(library.name().split(":")[1] + "-1.0-"
                + library.checksum().substring(0, 12) + ".jar")).toList();
        assertEquals(Files.getPosixFilePermissions(Files.createFile(directory.resolve("ordinary"))),
                Files.getPosixFilePermissions(files.getFirst()));

        try (JavaProcess process = JavaProcess.start(directory, "0", List.of("-jar", jar.toString()));
             HttpClient client = HttpClient.newHttpClient()) {
            process.await("HTTP ready at ");
            assertEquals(PAGE, process.get(client, "/"), process::log);
            assertEquals(NAMES, process.get(client, "/names"), process::log);
        }

        Files.delete(files.getFirst());
        byte[] content = Files.readAllBytes(files.getLast());
        Files.write(files.getLast(), Arrays.copyOf(content, content.length / 2));
        try (JavaProcess process = JavaProcess.start(directory, Map.of("JOLT_CONFIG", "missing"),
                List.of("-jar", jar.toString()))) {
            assertEquals(1, process.status(), process::log);
            assertEquals("", process.output());
            List<String> errors = process.errors().lines().toList();
            assertEquals(2, errors.size(), process::log);
            assertEquals("missing library: " + moved.toRealPath().resolve(moved.relativize(files.getFirst())),
                    errors.getFirst(), process::log);
            assertTrue(errors.get(1).startsWith("cannot read the library " + files.getLast().toRealPath() + ": "), process::log);
        }
    }

    @Test
    void librariesNeedTheAgent() throws Exception {
        Library library = new LibraryBuilder(directory, "base").install(directory.resolve("home/.jolt/libraries"));
        try (JavaProcess process = JavaProcess.startApplication(directory, false, Map.of("libraries.txt", library.name()),
                Map.of(), "-Duser.home=" + directory.resolve("home"))) {
            assertEquals(1, process.status(), process::log);
            assertTrue(process.log().contains("libraries need the agent: start java with -javaagent:jolt.jar"), process::log);
            assertFalse(process.log().contains("has no checksum"), process::log);
        }
    }

    /** The proxy rejects the connection, so the test needs no network. */
    @Test
    void missingLibraryIsRequestedFromMavenCentral() throws Exception {
        try (var proxy = new FixedAnswerServer("403 Forbidden\nContent-Length: 0", new byte[0], false);
             JavaProcess process = JavaProcess.startApplication(directory, false, Map.of("libraries.txt", "com.acme:base:1.0"),
                     Map.of(), "-javaagent:" + JavaProcess.framework(), "-Duser.home=" + directory.resolve("home"),
                     "-Dhttps.proxyHost=127.0.0.1", "-Dhttps.proxyPort=" + proxy.port())) {
            assertEquals(1, process.status(), process::log);

            assertEquals(List.of("CONNECT repo.maven.apache.org:443 HTTP/1.1"), proxy.requests());
            String address = "https://repo.maven.apache.org/maven2/com/acme/base/1.0/base-1.0.jar";
            assertTrue(process.log().contains("downloading com.acme:base:1.0 from " + address), process::log);
            assertTrue(process.log().contains("cannot download com.acme:base:1.0 from " + address + ": "), process::log);
            assertTrue(process.log().contains("; place its JAR at "
                    + directory.resolve("home/.jolt/libraries/com.acme/base/1.0/base-1.0.jar")), process::log);
        }
    }

    @Test
    void homeDirectoryIsNeededOnlyForLibraries() throws Exception {
        try (JavaProcess process = JavaProcess.startApplication(directory, false,
                Map.of("state/Store.java", "package state; class Store {}"), Map.of("JOLT_HTTP_PORT", "0"), "-Duser.home=")) {
            process.await("sources match the running application");
        }
    }

    /** The names of the providers and of the libraries have opposite orders. A module has a file with the name of theirs. */
    private List<Library> writeLibraries() throws Exception {
        Path stored = directory.resolve("home/.jolt/libraries");
        Library base = new LibraryBuilder(directory, "zbase")
                .source("base/Named.java", "package base; public interface Named {}")
                .source("base/ZFirst.java", "package base; public class ZFirst implements Named {}")
                .source("base/Source.java", SOURCE)
                .resource("base/name.txt", "zbase")
                .resource("META-INF/services/base.Named", "base.ZFirst").install(stored);
        Library driver = new LibraryBuilder(directory, "driver").using(base)
                .source("driver/Pooled.java", "package driver; public class Pooled extends base.Source {}")
                .source("driver/AFirst.java", "package driver; public class AFirst implements base.Named {}")
                .source("driver/Greeting.java", "package driver; public interface Greeting { String first(); }")
                .newerSource("driver/Greeting.java",
                        "package driver; public interface Greeting { String first(); String second(); }")
                .source("driver/AcmeDriver.java", DRIVER)
                .source("driver/Version.java", VERSION)
                .source("driver/Noisy.java", PLUGIN)
                .resource("base/name.txt", "driver")
                .resource("META-INF/services/base.Named", "driver.AFirst")
                .resource("META-INF/services/java.sql.Driver", "driver.AcmeDriver")
                .resource("META-INF/services/com.sun.source.util.Plugin", "driver.Noisy").install(stored);
        Path root = Files.createDirectories(directory.resolve("source"));
        ModuleFiles.writeResource(root, "state", "base/name.txt", "module");
        ModuleFiles.writeResource(root, "state", "state/" + nameOutsideOfAscii("größe.txt", "size.txt"), "special");
        Files.writeString(root.resolve("libraries.txt"), base.line() + "\n" + driver.line() + "\n");
        return List.of(base, driver);
    }
}
