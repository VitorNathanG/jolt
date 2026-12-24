package jolt.launch;

import jolt.config.ConfigurationException;
import jolt.config.EndSettings;
import jolt.config.SettingSources;
import jolt.config.SettingsReader;
import jolt.http.HttpHost;
import jolt.http.ListenerSettings;
import jolt.lifecycle.ApplicationProcess;
import jolt.lifecycle.ClosingGroup;
import jolt.lifecycle.EndLimits;
import jolt.spi.ApplicationObjects;
import jolt.web.runtime.Router;
import jolt.web.spi.RouteSource;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.SequencedMap;
import java.util.stream.Stream;

/** Starts a released application. */
public final class Launcher {
    private final OpenObjects created = new OpenObjects();
    private final ApplicationProcess process =
            new ApplicationProcess(Launcher::report, this::closeObjects, Launcher::logClosing);

    private Launcher() {}

    /**
     * Checks the libraries, creates the objects and then serves the routes, if there are any. After a failure, the created
     * objects are closed within a limit, and the process ends with status 1. It does not wait for threads and shutdown hooks
     * of the application, which may never finish. If the process ends otherwise, running requests get some time before the
     * objects are closed.
     */
    public static void start(Application application) {
        Launcher launcher = new Launcher();
        launcher.process.start(() -> launcher.run(application));
    }

    private void run(Application application) throws Throwable {
        PackagedLibraries.check();
        SettingSources sources = SettingSources.ofProcess();
        EndSettings end = EndSettings.in(sources, EndLimits.DEFAULT.requests(), EndLimits.DEFAULT.closing());
        process.limitEnd(new EndLimits(end.requestLimit(), end.closingLimit()));
        Object[] objects = application.createObjects(new SettingsReader(sources,
                keys -> sources.unreadKeys(keys).values().forEach(System.err::println)), created);
        serve(new Objects(objects), sources);
    }

    private void closeObjects(Duration limit) {
        ClosingGroup.closeAtTheEnd(List.of(), ClosingGroup.of(created.end(), Launcher::logClosing), limit,
                Launcher::logClosing);
    }

    private void serve(ApplicationObjects objects, SettingSources sources) {
        if (objects.implementing(RouteSource.class).isEmpty()) return;
        Router router = Router.of(objects);
        log("configuration file: " + sources.fileDescription());
        HttpHost http = new HttpHost(ListenerSettings.in(sources), router::dispatch, Launcher::log);
        process.serve(http::start, http::stop);
    }

    private static void report(Throwable failure) {
        switch (failure) {
            case ConfigurationException invalid -> invalid.lines().forEach(System.err::println);
            case PackagedLibraries.UnusableException unusable -> unusable.lines().forEach(System.err::println);
            default -> failure.printStackTrace();
        }
    }

    private static void log(String message) { System.out.println("[jolt] " + message); }

    /** An application without routes can write its results to the standard output. */
    private static void logClosing(String message) { System.err.println("[jolt] " + message); }

    /**
     * Collects objects in the order of their creation until the process ends. This also keeps those reachable that no thread
     * and no other object uses.
     */
    private static final class OpenObjects implements CreatedObjects {
        private final SequencedMap<String, Object> objects = new LinkedHashMap<>();
        private boolean ended;

        @Override
        public void add(Object object) { add(object.getClass().getName(), object); }

        /** Fails after the end, which ends a start that still creates objects. */
        @Override
        public synchronized void add(String name, Object object) {
            if (ended) throw new IllegalStateException("the process ends");
            objects.put(name, object);
        }

        private synchronized SequencedMap<String, Object> end() {
            ended = true;
            return new LinkedHashMap<>(objects);
        }
    }

    private record Objects(Object[] all) implements ApplicationObjects {
        @Override
        public <T> List<T> implementing(Class<T> type) {
            return Stream.of(all).filter(type::isInstance).map(type::cast).toList();
        }
    }
}
