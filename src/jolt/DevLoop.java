package jolt;

import jolt.http.HttpHost;
import jolt.reload.ReloadEngine;
import jolt.source.SourceWatcher;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

/** Composition root for the compiler, reload engine, source watcher, and HTTP host. */
public final class DevLoop {
    private static final long WATCH_INTERVAL_MILLIS = 5;

    public static void main(String[] arguments) throws Exception {
        Path sourceRoot = sourceRoot(arguments);
        Path workRoot = Path.of("work").toAbsolutePath();
        Path frameworkJar = Path.of(DevLoop.class.getProtectionDomain().getCodeSource().getLocation().toURI());

        ReloadEngine reloads = new ReloadEngine(
                sourceRoot,
                Files.createDirectories(workRoot.resolve("out")),
                Files.createDirectories(workRoot.resolve("tmp")),
                frameworkJar,
                DevLoop::log);

        log("jolt dev loop — Java " + System.getProperty("java.version")
                + " (" + System.getProperty("java.vm.name") + ")");
        log("watching " + sourceRoot);
        log("tier-1 hot swap: " + (reloads.hotSwapAvailable()
                ? "enabled" : "UNAVAILABLE (run with -javaagent:jolt.jar)"));

        reloads.initialize();
        log("module DAG: " + reloads.graphDescription());
        log("initial build complete — layers (bottom→top): " + reloads.moduleOrder());

        HttpHost http = new HttpHost(configuredPort(), reloads::dispatch, DevLoop::log);
        http.start();

        SourceWatcher watcher = new SourceWatcher(sourceRoot, WATCH_INTERVAL_MILLIS);
        watcher.watch(changes -> onChange(sourceRoot, reloads, changes));
    }

    private static Path sourceRoot(String[] arguments) {
        Path root = Path.of(arguments.length > 0 ? arguments[0] : "examples/visitors").toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) throw new IllegalArgumentException("source root not found: " + root);
        return root;
    }

    private static int configuredPort() {
        String configured = System.getenv().getOrDefault("JOLT_HTTP_PORT", "8080");
        try {
            return Integer.parseInt(configured);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("invalid JOLT_HTTP_PORT: " + configured, e);
        }
    }

    private static void onChange(Path sourceRoot, ReloadEngine reloads, Set<Path> changes) {
        log("change detected: " + changes.stream().map(sourceRoot::relativize).map(Path::toString).toList());
        reloads.reload(changes);
    }

    private static void log(String message) { System.out.println("[jolt] " + message); }
}
