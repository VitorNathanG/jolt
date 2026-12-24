package jolt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import jolt.release.ReleaseBuild;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Starts applications with settings as releases and in development, each in its own process. */
class ConfigurationTest {
    private static final String WEB = """
            package web;
            import jolt.web.*;
            @Controller public class Web {
                @Get("/") public HttpResponse<byte[]> get() { return HttpResponse.text(200, "served"); }
            }
            """;

    /** Has every type, and every form of code that creates one. */
    private static final Map<String, String> VALID = Map.of(
            "base/Level.java", "package base; public enum Level { LOW, HIGH { public String toString() { return \"high\"; } } }",
            "app/Kind.java", "package app; enum Kind { A, B }",
            "app/All.java", """
                    package app;
                    import java.net.URI;
                    import java.nio.file.Path;
                    import java.time.Duration;
                    import java.util.*;
                    import jolt.api.*;
                    @Config("app.all") public record All(String text, boolean flag, int small, long large, double ratio,
                            Duration wait0, Path file, URI address, base.Level level, @Default("B, A") List<Kind> kinds,
                            Optional<Integer> some, Optional<base.Level> none, @Default("1,2") List<Long> numbers) {}
                    """,
            "app/Start.java", """
                    package app;
                    @jolt.api.Service public class Start {
                        public Start(All all) { System.out.println("created " + all); }
                    }
                    """);

    private static final String CREATED = "created All[text= José , flag=true, small=-1, large=3000000000, ratio=0.5,"
            + " wait0=PT1M, file=/tmp/x, address=http://a/b, level=high, kinds=[B, A], some=Optional[7],"
            + " none=Optional.empty, numbers=[]]";

    /** The first record prints when it is constructed. The last one starts a thread that would keep the process alive. */
    private static final Map<String, String> INVALID = Map.of(
            "app/First.java", """
                    package app;
                    @jolt.api.Config("first") public record First(String host, int port) {
                        public First { System.out.println("created First"); }
                    }
                    """,
            "last/Last.java", """
                    package last;
                    @jolt.api.Config("last") public record Last(String key) {
                        public Last {
                            new Thread(() -> { while (true) Thread.onSpinWait(); }).start();
                            throw new IllegalStateException(key);
                        }
                    }
                    """,
            "app/Start.java", """
                    package app;
                    @jolt.api.Service public class Start {
                        public Start() { System.out.println("created Start"); }
                    }
                    """);

    @TempDir
    private Path directory;
    private Path file;

    @BeforeEach
    void resolveDirectory() throws IOException {
        directory = directory.toRealPath();
        file = directory.resolve("application.properties");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void valuesOfAllTypesReachTheApplication(boolean release) throws Exception {
        Files.writeString(file, """
                app.all.text=\\u0020José\\u0020
                app.all.flag=true
                app.all.small=file
                app.all.large=3000000000
                app.all.ratio=.5
                app.all.wait0=PT60S
                app.all.file=/tmp/x
                app.all.address=http://a/b
                app.all.level=LOW
                """);
        Map<String, String> variables = Map.of("APP_ALL_SMALL", "-1", "APP_ALL_LEVEL", "LOW", "APP_ALL_SOME", "7",
                "APP_ALL_NUMBERS", "", "JOLT_HTTP_PORT", "0");

        try (JavaProcess process = start(release, VALID, variables, "-Dapp.all.level=HIGH")) {
            if (release) assertEquals(0, process.status(), process::log);
            else process.await("sources match the running application");
            assertEquals(List.of(CREATED), process.output().lines().filter(line -> line.startsWith("created")).toList(),
                    process::log);
            assertEquals("", process.errors());
            assertEquals(!release, process.output().contains("[jolt] configuration file: " + file + "\n"), process::log);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void allErrorsEndTheStartWithoutValues(boolean release) throws Exception {
        Files.writeString(file, "first.port=secret\nfirst.prot=secret\n");

        try (JavaProcess process = start(release, INVALID, Map.of("LAST_KEY", "secret", "JOLT_HTTP_PORT", "0"))) {
            assertEquals(1, process.status(), process::log);
            assertEquals(List.of(
                    "configuration warning: first.prot in " + file + " is not read by any record",
                    "configuration error: first.host (String) is missing; looked at property first.host,"
                            + " variable FIRST_HOST and " + file,
                    "configuration error: first.port in " + file + " is not a valid int",
                    "configuration error: last.Last (prefix last) threw java.lang.IllegalStateException at Last.java:5;"
                            + " its message is left out because it can contain a value"),
                    (release ? process.errors().lines() : process.output().lines().filter(line -> line.contains(" configuration "))
                            .filter(line -> !line.contains("configuration file: ")).map(line -> line.replaceFirst("\\[jolt] ", "")))
                            .toList(), process::log);
            assertFalse(process.log().contains("secret"), process::log);
            assertFalse(process.log().contains("created"), process::log);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void unusableFileEndsTheStart(boolean release) throws Exception {
        try (JavaProcess process = start(release, Map.of("web/Web.java", WEB), Map.of("JOLT_CONFIG", "missing"))) {
            assertEquals(1, process.status(), process::log);
            assertTrue(process.log().contains("configuration error: " + directory.resolve("missing")
                    + ", named by variable JOLT_CONFIG, does not exist\n"), process::log);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void portInUseEndsTheStart(boolean release) throws Exception {
        try (ServerSocket used = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
             JavaProcess process = start(release, Map.of("web/Web.java", WEB),
                     Map.of("JOLT_HTTP_PORT", String.valueOf(used.getLocalPort())))) {
            assertEquals(1, process.status(), process::log);
            assertTrue(process.log().contains("configuration error: cannot listen on 127.0.0.1:" + used.getLocalPort()
                    + " (address from its default, port from variable JOLT_HTTP_PORT): Address already in use\n"),
                    process::log);
        }
    }

    @Test
    void propertyOfThePortWinsInARelease() throws Exception {
        try (JavaProcess process = start(true, Map.of("web/Web.java", WEB), Map.of("JOLT_HTTP_PORT", "invalid"),
                "-Djolt.http.port=0")) {
            process.await("[jolt] HTTP ready at http://127.0.0.1:");
            assertTrue(process.output().contains("[jolt] configuration file: " + file + " (absent)\n"), process::log);
        }
    }

    /** The last line of a reload tells that it reported everything. */
    @Test
    void changedListenerIsReportedOnceInDevelopment() throws Exception {
        Files.writeString(file, "jolt.http.port=0\n");
        try (JavaProcess process = start(false, Map.of("web/Web.java", WEB), Map.of())) {
            process.await("sources match the running application");
            Files.writeString(file, "jolt.http.port=1\njolt.http.address=0.0.0.0\n");
            process.awaitCount("profile: no-change", 2);
            Files.writeString(file, "jolt.http.port=1\njolt.http.address=0.0.0.0\nunrelated=1\n");
            process.awaitCount("profile: no-change", 3);
            assertEquals(List.of("[jolt] jolt.http.address changed; restart to apply it",
                    "[jolt] jolt.http.port changed; restart to apply it"),
                    process.output().lines().filter(line -> line.contains("restart")).toList(), process::log);
        }
    }

    private JavaProcess start(boolean release, Map<String, String> sources, Map<String, String> variables,
                              String... options) throws Exception {
        Path root = directory.resolve("source");
        for (var source : sources.entrySet()) {
            Path path = root.resolve(source.getKey());
            Files.createDirectories(path.getParent());
            Files.writeString(path, source.getValue());
        }
        List<String> arguments = new ArrayList<>(List.of(options));
        if (release) {
            Path jar = directory.resolve("app.jar");
            new ReleaseBuild(JavaProcess.framework(), note -> {}).build(root.toString(), jar.toString());
            arguments.addAll(List.of("-jar", jar.toString()));
        } else {
            Stream.of("-cp", JavaProcess.framework().toString(), "jolt.DevLoop", root.toString()).forEach(arguments::add);
        }
        return JavaProcess.start(directory, variables, arguments);
    }
}
