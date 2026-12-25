package jolt.reload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;
import jolt.config.SettingSources;
import jolt.library.Libraries;
import jolt.library.LibraryBuilder;
import jolt.lifecycle.EndLimits;
import jolt.source.ModuleFiles;
import jolt.spi.ApplicationObjects;
import jolt.web.HttpHeaders;
import jolt.web.HttpRequest;
import jolt.web.HttpResponse;
import jolt.web.runtime.Router;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;

/** Runs an application from sources in a temporary directory, which a test edits between reloads. */
abstract class EngineTest {
    static final long LIMIT_SECONDS = 20;

    @TempDir
    private Path directory;
    final List<String> log = new CopyOnWriteArrayList<>();
    /** Runs after each line of the log. */
    Consumer<String> onLog = _ -> {};
    /** The settings that reloads published. */
    final List<SettingSources> published = new ArrayList<>();
    ReloadEngine<Router> engine;

    @BeforeEach
    void createEngine() throws URISyntaxException { engine = newEngine(Router::of); }

    <V> ReloadEngine<V> newEngine(Function<ApplicationObjects, V> component) throws URISyntaxException {
        return newEngine(component, EndLimits.DEFAULT.closing());
    }

    <V> ReloadEngine<V> newEngine(Function<ApplicationObjects, V> component, SettingSources settings)
            throws URISyntaxException {
        return newEngine(component, settings, LibraryBuilder.noLibraries(directory.resolve("source")));
    }

    <V> ReloadEngine<V> newEngine(Function<ApplicationObjects, V> component, SettingSources settings, Libraries libraries)
            throws URISyntaxException {
        return newEngine(component, settings, libraries, EndLimits.DEFAULT.closing());
    }

    <V> ReloadEngine<V> newEngine(Function<ApplicationObjects, V> component, Duration closingLimit) throws URISyntaxException {
        return newEngine(component, SettingSources.read(Map.of(), Map.of(), settingsFile()),
                LibraryBuilder.noLibraries(directory.resolve("source")), closingLimit);
    }

    private <V> ReloadEngine<V> newEngine(Function<ApplicationObjects, V> component, SettingSources settings,
                                          Libraries libraries, Duration closingLimit) throws URISyntaxException {
        Path framework = Path.of(ReloadEngine.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        return new ReloadEngine<>(directory.resolve("source"), directory.resolve("out"), directory.resolve("staging"),
                framework, libraries, settings, closingLimit, component, published::add, line -> {
                    log.add(line);
                    onLog.accept(line);
                });
    }

    Path settingsFile() { return directory.resolve("application.properties"); }

    Path source(String file) { return ModuleFiles.source(directory.resolve("source"), file); }

    void write(String file, String text) throws IOException {
        ModuleFiles.write(directory.resolve("source"), file, text);
    }

    Path resource(String module, String name) { return ModuleFiles.resource(directory.resolve("source"), module, name); }

    void writeResource(String module, String name, String text) throws IOException {
        ModuleFiles.writeResource(directory.resolve("source"), module, name, text);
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

    /** A view for applications without routes. */
    static Map<String, Supplier<?>> byClassName(ApplicationObjects objects) {
        Map<String, Supplier<?>> suppliers = new HashMap<>();
        for (Supplier<?> supplier : objects.implementing(Supplier.class))
            suppliers.put(supplier.getClass().getName(), supplier);
        return suppliers;
    }

    static <T> FutureTask<T> start(Callable<T> action) {
        FutureTask<T> task = new FutureTask<>(action);
        Thread.ofPlatform().daemon().start(task);
        return task;
    }

    static <T> T result(FutureTask<T> task) throws Exception { return task.get(LIMIT_SECONDS, TimeUnit.SECONDS); }

    /** Runs the action in another thread and waits for its end. */
    static <T> T elsewhere(Callable<T> action) throws Exception { return result(start(action)); }

    void reloadElsewhere(ReloadEngine<?> application, String outcome) throws Exception {
        int before = log.size();
        elsewhere(() -> {
            application.reload();
            return null;
        });
        List<String> profiles = log.stream().skip(before).filter(line -> line.startsWith("profile: ")).toList();
        assertEquals(1, profiles.size(), log::toString);
        assertTrue(profiles.getFirst().startsWith("profile: " + outcome + " "), log::toString);
    }

    List<String> closings() { return log.stream().filter(line -> line.startsWith("closed: ")).toList(); }

    void awaitClosings(int count) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LIMIT_SECONDS);
        while (closings().size() < count) {
            assertTrue(System.nanoTime() < deadline, log::toString);
            Thread.sleep(5);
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

    static void awaitRelease(WeakReference<ClassLoader> loader) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LIMIT_SECONDS);
        while (loader.get() != null) {
            if (System.nanoTime() > deadline) fail("the classloader is still reachable");
            System.gc();
            Thread.sleep(10);
        }
    }

    void assertRejectedFor(String reason) {
        assertTrue(log.stream().anyMatch(line -> line.startsWith("ERROR during reload: ") && line.contains(reason)),
                log::toString);
    }
}
