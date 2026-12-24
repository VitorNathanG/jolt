package jolt;

import jolt.config.ConfigurationException;
import jolt.config.EndSettings;
import jolt.config.SettingSources;
import jolt.http.HttpHost;
import jolt.http.ListenerSettings;
import jolt.library.Libraries;
import jolt.library.LibraryException;
import jolt.library.LibraryFile;
import jolt.lifecycle.ApplicationProcess;
import jolt.lifecycle.EndLimits;
import jolt.reload.ReloadEngine;
import jolt.runtime.Agent;
import jolt.source.SourceRoot;
import jolt.source.SourceWatcher;
import jolt.web.runtime.Router;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/** Composition root for the compiler, reload engine, router, source watcher, and HTTP host. */
public final class DevLoop {
    private static final long WATCH_INTERVAL_MILLIS = 5;

    /** Missing until the start has read its arguments and settings. */
    private volatile Optional<ReloadEngine<Router>> application = Optional.empty();
    private final ApplicationProcess process = new ApplicationProcess(
            DevLoop::report, _ -> application.ifPresent(ReloadEngine::end), DevLoop::log);

    private DevLoop() {}

    public static void main(String[] arguments) {
        DevLoop loop = new DevLoop();
        loop.process.start(() -> loop.run(arguments));
    }

    private static void report(Throwable failure) {
        switch (failure) {
            case ConfigurationException invalid -> invalid.lines().forEach(DevLoop::log);
            case LibraryException unusable -> unusable.errors().forEach(DevLoop::log);
            default -> failure.printStackTrace();
        }
    }

    private void run(String[] arguments) throws Throwable {
        if (arguments.length != 1 || arguments[0].isEmpty())
            throw new IllegalArgumentException("usage: jolt.DevLoop <source root>");
        Path sourceRoot = SourceRoot.of(arguments[0]);
        Path workRoot = Path.of("work").toAbsolutePath();
        Path frameworkJar = Path.of(DevLoop.class.getProtectionDomain().getCodeSource().getLocation().toURI());

        Libraries libraries = librariesOf(sourceRoot);
        SettingSources settings = SettingSources.ofProcess();
        ProcessSettings start = ProcessSettings.in(settings);
        EndLimits limits = new EndLimits(start.end().requestLimit(), start.end().closingLimit());
        process.limitEnd(limits);
        ReloadEngine<Router> reloads = new ReloadEngine<>(
                sourceRoot,
                ownDirectory(workRoot.resolve("out")),
                ownDirectory(workRoot.resolve("tmp")),
                frameworkJar,
                libraries,
                settings,
                limits.closing(),
                Router::of,
                new SettingChanges(start)::report,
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

        HttpHost http = new HttpHost(start.listener(),
                request -> reloads.use(router -> router.dispatch(request)), DevLoop::log);
        process.serve(http::start, http::stop);

        try {
            new SourceWatcher(sourceRoot, List.of(settings.file(), libraries.file()), WATCH_INTERVAL_MILLIS,
                    reloads::reload, DevLoop::log).watch();
        } catch (Throwable fatal) {
            log("FATAL " + fatal + " — stopping");
        } finally {
            // An ordinary exit waits for the application's shutdown hooks, which may never finish after a fatal error.
            Runtime.getRuntime().halt(1);
        }
    }

    /** Adds the libraries to the class path, before anything can ask for a class or provider in them. */
    private static Libraries librariesOf(Path sourceRoot) throws LibraryException, IOException {
        LibraryFile file = LibraryFile.in(sourceRoot);
        if (file.listsLibraries() && !Agent.isActive())
            throw new IllegalStateException("libraries need the agent: start java with -javaagent:jolt.jar");
        Libraries libraries = Libraries.of(file, DevLoop::log);
        for (Path jar : libraries.jars()) Agent.addToClassPath(jar);
        return libraries;
    }

    /** The settings that are read only when the process starts. */
    private record ProcessSettings(ListenerSettings listener, EndSettings end) {
        static ProcessSettings in(SettingSources sources) {
            return new ProcessSettings(ListenerSettings.in(sources),
                    EndSettings.in(sources, EndLimits.DEFAULT.requests(), EndLimits.DEFAULT.closing()));
        }

        Stream<String> changesSince(ProcessSettings start, ProcessSettings previous) {
            return Stream.concat(listener.changesSince(start.listener, previous.listener), end.changesSince(start.end, previous.end));
        }
    }

    /** Tells that the running process does not use a changed setting. */
    private static final class SettingChanges {
        private final ProcessSettings start;
        private ProcessSettings previous;

        private SettingChanges(ProcessSettings start) {
            this.start = start;
            this.previous = start;
        }

        private void report(SettingSources settings) {
            ProcessSettings current = ProcessSettings.in(settings);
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
