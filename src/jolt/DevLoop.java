package jolt;

import jolt.config.ConfigurationException;
import jolt.config.SettingSources;
import jolt.http.HttpHost;
import jolt.http.ListenerSettings;
import jolt.lifecycle.ApplicationProcess;
import jolt.reload.ReloadEngine;
import jolt.source.SourceRoot;
import jolt.source.SourceWatcher;
import jolt.web.runtime.Router;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/** Composition root for the compiler, reload engine, router, source watcher, and HTTP host. */
public final class DevLoop {
    private static final long WATCH_INTERVAL_MILLIS = 5;

    /** Missing until the start has read its arguments and settings. */
    private volatile Optional<ReloadEngine<Router>> application = Optional.empty();
    private final ApplicationProcess process = new ApplicationProcess(
            DevLoop::report, () -> application.ifPresent(ReloadEngine::end), DevLoop::log);

    private DevLoop() {}

    public static void main(String[] arguments) {
        DevLoop loop = new DevLoop();
        loop.process.start(() -> loop.run(arguments));
    }

    private static void report(Throwable failure) {
        if (failure instanceof ConfigurationException invalid) invalid.lines().forEach(DevLoop::log);
        else failure.printStackTrace();
    }

    private void run(String[] arguments) throws Throwable {
        if (arguments.length != 1 || arguments[0].isEmpty())
            throw new IllegalArgumentException("usage: jolt.DevLoop <source root>");
        Path sourceRoot = SourceRoot.of(arguments[0]);
        Path workRoot = Path.of("work").toAbsolutePath();
        Path frameworkJar = Path.of(DevLoop.class.getProtectionDomain().getCodeSource().getLocation().toURI());

        SettingSources settings = SettingSources.ofProcess();
        ListenerSettings listener = ListenerSettings.in(settings);
        ReloadEngine<Router> reloads = new ReloadEngine<>(
                sourceRoot,
                ownDirectory(workRoot.resolve("out")),
                ownDirectory(workRoot.resolve("tmp")),
                frameworkJar,
                settings,
                Router::of,
                new ListenerChanges(listener)::report,
                DevLoop::log);
        application = Optional.of(reloads);

        log("jolt dev loop — Java " + System.getProperty("java.version")
                + " (" + System.getProperty("java.vm.name") + ")");
        log("watching " + sourceRoot);
        SourceRoot.noteAboutLinks(sourceRoot).ifPresent(DevLoop::log);
        log("configuration file: " + settings.fileDescription());
        log("tier-1 hot swap: " + (reloads.hotSwapAvailable()
                ? "enabled" : "UNAVAILABLE (run with -javaagent:jolt.jar)"));

        reloads.initialize();
        if (reloads.moduleOrder().isEmpty()) log(SourceRoot.withoutModules(sourceRoot));
        log("module DAG: " + reloads.graphDescription());
        log("initial build complete — layers (bottom→top): " + reloads.moduleOrder());

        HttpHost http = new HttpHost(listener,
                request -> reloads.use(router -> router.dispatch(request)), DevLoop::log);
        process.serve(http::start, http::stop);

        try {
            new SourceWatcher(sourceRoot, settings.file(), WATCH_INTERVAL_MILLIS, reloads::reload, DevLoop::log).watch();
        } catch (Throwable fatal) {
            log("FATAL " + fatal + " — stopping");
        } finally {
            // An ordinary exit waits for the application's shutdown hooks, which may never finish after a fatal error.
            Runtime.getRuntime().halt(1);
        }
    }

    /** Tells that the running server does not use a changed setting. */
    private static final class ListenerChanges {
        private final ListenerSettings start;
        private ListenerSettings previous;

        private ListenerChanges(ListenerSettings start) {
            this.start = start;
            this.previous = start;
        }

        private void report(SettingSources settings) {
            ListenerSettings current = ListenerSettings.in(settings);
            current.changesSince(start, previous).forEach(key -> log(key + " changed; restart to apply it"));
            previous = current;
        }
    }

    /** Reloads read earlier outputs, which another loop in the same directory must not replace. */
    private static Path ownDirectory(Path parent) throws IOException {
        return Files.createTempDirectory(Files.createDirectories(parent), "run-");
    }

    private static void log(String message) { System.out.println("[jolt] " + message); }
}
