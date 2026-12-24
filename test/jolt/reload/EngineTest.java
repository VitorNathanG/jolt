package jolt.reload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;
import jolt.config.SettingSources;
import jolt.spi.ApplicationObjects;
import jolt.web.HttpHeaders;
import jolt.web.HttpRequest;
import jolt.web.HttpResponse;
import jolt.web.runtime.Router;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;

/** Runs an application from sources in a temporary directory, which a test edits between reloads. */
abstract class EngineTest {
    @TempDir
    private Path directory;
    final List<String> log = new ArrayList<>();
    /** The settings that reloads published. */
    final List<SettingSources> published = new ArrayList<>();
    ReloadEngine<Router> engine;

    @BeforeEach
    void createEngine() throws URISyntaxException { engine = newEngine(Router::of); }

    <V> ReloadEngine<V> newEngine(Function<ApplicationObjects, V> component) throws URISyntaxException {
        return newEngine(component, SettingSources.read(Map.of(), Map.of(), settingsFile()));
    }

    <V> ReloadEngine<V> newEngine(Function<ApplicationObjects, V> component, SettingSources settings)
            throws URISyntaxException {
        Path framework = Path.of(ReloadEngine.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        return new ReloadEngine<>(directory.resolve("source"), directory.resolve("out"), directory.resolve("staging"),
                framework, settings, component, published::add, log::add);
    }

    Path settingsFile() { return directory.resolve("application.properties"); }

    Path source(String file) { return directory.resolve("source").resolve(file); }

    void write(String file, String text) throws IOException {
        Path path = source(file);
        Files.createDirectories(path.getParent());
        Files.writeString(path, text);
    }

    void delete(String file) throws IOException { Files.delete(source(file)); }

    String get(String path) {
        try {
            HttpRequest request = new HttpRequest("GET", path, Map.of(), HttpHeaders.empty(), new byte[0]);
            HttpResponse<byte[]> response = engine.use(router -> router.dispatch(request));
            assertEquals(200, response.status(), log::toString);
            return new String(response.body(), StandardCharsets.UTF_8);
        } catch (Throwable e) {
            throw new AssertionError("request failed: " + path + " " + log, e);
        }
    }

    List<Path> outputFiles() throws IOException {
        try (Stream<Path> files = Files.walk(directory.resolve("out"))) {
            return files.filter(Files::isRegularFile).sorted().toList();
        }
    }

    /** The location is the end of a path with a line, and the reason the start of the text after it. */
    static void assertWiringRejected(List<String> log, String location, String reason) {
        assertTrue(log.stream().anyMatch(line -> line.startsWith("compile error [")
                && line.contains(location + ": error: " + reason)), log::toString);
        assertTrue(log.contains("reload aborted — previous code keeps running"), log::toString);
        assertTrue(log.getLast().startsWith("profile: wiring-rejected "), log::toString);
        assertTrue(log.stream().noneMatch(line -> line.startsWith("ERROR during reload: ")), log::toString);
    }

    void assertRejectedFor(String reason) {
        assertTrue(log.stream().anyMatch(line -> line.startsWith("ERROR during reload: ") && line.contains(reason)),
                log::toString);
    }
}
