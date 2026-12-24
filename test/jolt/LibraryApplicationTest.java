package jolt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import jolt.library.LibraryBuilder;
import jolt.library.LibraryBuilder.Library;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Runs an application with libraries as its own process. */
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
                        @jolt.api.Kept public static javax.sql.DataSource source() { return new driver.Pooled(); }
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
                        public Page(driver.Greeting greeting, javax.sql.DataSource source) {
                            this.greeting = greeting;
                            this.source = source;
                        }
                        @Get("/") public HttpResponse<byte[]> index() throws Exception {
                            String names = ServiceLoader.load(base.Named.class).stream()
                                    .map(found -> found.type().getSimpleName()).collect(Collectors.joining(","));
                            long plugins = ServiceLoader.load(com.sun.source.util.Plugin.class).stream().count();
                            return HttpResponse.text(200, String.join(" ", new state.Store().name(), greeting.first(),
                                    greeting.second(), names, "plugins=" + plugins, "timeout=" + source.getLoginTimeout(),
                                    java.sql.DriverManager.getDriver("jdbc:acme:x").getClass().getName()));
                        }
                    }
                    """);

    @TempDir
    private Path directory;

    @Test
    void modulesUseLibrariesInDevelopment() throws Exception {
        writeLibraries();
        try (JavaProcess process = JavaProcess.startApplication(directory, false, SOURCES, Map.of("JOLT_HTTP_PORT", "0"),
                "-javaagent:" + JavaProcess.framework(), "-Duser.home=" + directory.resolve("home"));
             HttpClient client = HttpClient.newHttpClient()) {
            process.await("sources match the running application");

            assertEquals("source first second ZFirst,AFirst plugins=1 timeout=7 driver.AcmeDriver",
                    process.get(client, "/"), process::log);

            Files.writeString(directory.resolve("source/libraries.txt"), "# none");
            process.await("libraries.txt changed; restart to apply it");
            assertFalse(process.log().contains("the plugin runs"), process::log);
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

    @Test
    void homeDirectoryIsNeededOnlyForLibraries() throws Exception {
        try (JavaProcess process = JavaProcess.startApplication(directory, false,
                Map.of("state/Store.java", "package state; class Store {}"), Map.of("JOLT_HTTP_PORT", "0"), "-Duser.home=")) {
            process.await("sources match the running application");
        }
    }

    /** The names of the providers and of the libraries have opposite orders. */
    private void writeLibraries() throws Exception {
        Path stored = directory.resolve("home/.jolt/libraries");
        Library base = new LibraryBuilder(directory, "zbase")
                .source("base/Named.java", "package base; public interface Named {}")
                .source("base/ZFirst.java", "package base; public class ZFirst implements Named {}")
                .source("base/Source.java", SOURCE)
                .resource("META-INF/services/base.Named", "base.ZFirst").install(stored);
        Library driver = new LibraryBuilder(directory, "driver").using(base)
                .source("driver/Pooled.java", "package driver; public class Pooled extends base.Source {}")
                .source("driver/AFirst.java", "package driver; public class AFirst implements base.Named {}")
                .source("driver/Greeting.java", "package driver; public interface Greeting { String first(); }")
                .newerSource("driver/Greeting.java",
                        "package driver; public interface Greeting { String first(); String second(); }")
                .source("driver/AcmeDriver.java", DRIVER)
                .source("driver/Noisy.java", PLUGIN)
                .resource("META-INF/services/base.Named", "driver.AFirst")
                .resource("META-INF/services/java.sql.Driver", "driver.AcmeDriver")
                .resource("META-INF/services/com.sun.source.util.Plugin", "driver.Noisy").install(stored);
        Files.createDirectories(directory.resolve("source"));
        Files.writeString(directory.resolve("source/libraries.txt"), base.line() + "\n" + driver.line() + "\n");
    }
}
