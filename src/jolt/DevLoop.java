package jolt;

import jolt.http.HttpHost;
import jolt.reload.ReloadEngine;
import jolt.source.SourceWatcher;
import jolt.web.runtime.Router;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

/** Composition root for the compiler, reload engine, router, source watcher, and HTTP host. */
public final class DevLoop {
    private static final long WATCH_INTERVAL_MILLIS = 5;

    public static void main(String[] arguments) throws Throwable {
        Path sourceRoot = sourceRoot(arguments);
        Path workRoot = Path.of("work").toAbsolutePath();
        Path frameworkJar = Path.of(DevLoop.class.getProtectionDomain().getCodeSource().getLocation().toURI());

        ReloadEngine<Router> reloads = new ReloadEngine<>(
                sourceRoot,
                ownDirectory(workRoot.resolve("out")),
                ownDirectory(workRoot.resolve("tmp")),
                frameworkJar,
                Router::of,
                DevLoop::log);

        log("jolt dev loop — Java " + System.getProperty("java.version")
                + " (" + System.getProperty("java.vm.name") + ")");
        log("watching " + sourceRoot);
        List<String> links = linkedDirectories(sourceRoot);
        if (!links.isEmpty())
            log("ignored links to directories: " + links + " — a module must be a directory itself");
        log("tier-1 hot swap: " + (reloads.hotSwapAvailable()
                ? "enabled" : "UNAVAILABLE (run with -javaagent:jolt.jar)"));

        reloads.initialize();
        if (reloads.moduleOrder().isEmpty())
            log("no modules in " + sourceRoot + " — each directory with Java files is a module");
        log("module DAG: " + reloads.graphDescription());
        log("initial build complete — layers (bottom→top): " + reloads.moduleOrder());

        HttpHost http = new HttpHost(configuredPort(),
                request -> reloads.use(router -> router.dispatch(request)), DevLoop::log);
        http.start();

        try {
            new SourceWatcher(sourceRoot, WATCH_INTERVAL_MILLIS, reloads::reload, DevLoop::log).watch();
        } catch (Throwable fatal) {
            log("FATAL " + fatal + " — stopping");
        } finally {
            // An ordinary exit waits for the application's shutdown hooks, which may never finish after a fatal error.
            Runtime.getRuntime().halt(1);
        }
    }

    /** Reloads read earlier outputs, which another loop in the same directory must not replace. */
    private static Path ownDirectory(Path parent) throws IOException {
        return Files.createTempDirectory(Files.createDirectories(parent), "run-");
    }

    /** Resolves links, because the watcher does not follow a link given as its root. */
    private static Path sourceRoot(String[] arguments) throws IOException {
        if (arguments.length != 1 || arguments[0].isEmpty())
            throw new IllegalArgumentException("usage: jolt.DevLoop <source root>");
        Path root = Path.of(arguments[0]).toAbsolutePath();
        if (!Files.exists(root)) throw new IllegalArgumentException("source root not found: " + root);
        if (!Files.isDirectory(root)) throw new IllegalArgumentException("source root is not a directory: " + root);
        return root.toRealPath();
    }

    private static List<String> linkedDirectories(Path root) throws IOException {
        try (Stream<Path> entries = Files.list(root)) {
            return entries.filter(entry -> Files.isSymbolicLink(entry) && Files.isDirectory(entry))
                    .map(entry -> entry.getFileName().toString())
                    .sorted()
                    .toList();
        }
    }

    private static int configuredPort() {
        String configured = System.getenv().getOrDefault("JOLT_HTTP_PORT", "8080");
        try {
            return Integer.parseInt(configured);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("invalid JOLT_HTTP_PORT: " + configured, e);
        }
    }

    private static void log(String message) { System.out.println("[jolt] " + message); }
}
