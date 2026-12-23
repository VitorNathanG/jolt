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
import java.util.stream.Stream;
import jolt.api.HttpHeaders;
import jolt.api.HttpRequest;
import jolt.api.HttpResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;

/** Runs an application from sources in a temporary directory, which a test edits between reloads. */
abstract class EngineTest {
    @TempDir
    private Path directory;
    final List<String> log = new ArrayList<>();
    ReloadEngine engine;

    @BeforeEach
    void createEngine() throws URISyntaxException {
        Path framework = Path.of(ReloadEngine.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        engine = new ReloadEngine(directory.resolve("source"), directory.resolve("out"), directory.resolve("staging"),
                framework, log::add);
    }

    Path source(String file) { return directory.resolve("source").resolve(file); }

    void write(String file, String text) throws IOException {
        Path path = source(file);
        Files.createDirectories(path.getParent());
        Files.writeString(path, text);
    }

    void delete(String file) throws IOException { Files.delete(source(file)); }

    String get(String path) {
        try {
            HttpResponse<byte[]> response =
                    engine.dispatch(new HttpRequest("GET", path, Map.of(), HttpHeaders.empty(), new byte[0]));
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

    void assertRejectedFor(String reason) {
        assertTrue(log.stream().anyMatch(line -> line.startsWith("ERROR during reload: ") && line.contains(reason)),
                log::toString);
    }
}
