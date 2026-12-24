package jolt.launch;

import jolt.config.ConfigurationException;
import jolt.config.SettingSources;
import jolt.config.SettingsReader;
import jolt.http.HttpHost;
import jolt.http.ListenerSettings;
import jolt.spi.ApplicationObjects;
import jolt.web.runtime.Router;
import jolt.web.spi.RouteSource;

import java.io.IOException;
import java.util.List;
import java.util.stream.Stream;

/** Starts a released application. */
public final class Launcher {
    /** Keeps objects until the process ends that no thread and no other object uses. */
    private static Object[] running;

    private Launcher() {}

    /**
     * Creates the objects and then serves the routes, if there are any. After a failure the process ends with status 1. It
     * does not wait for threads and shutdown hooks of the application, which may never finish.
     */
    public static void start(Application application) {
        try {
            SettingSources sources = SettingSources.ofProcess();
            running = application.createObjects(new SettingsReader(sources,
                    keys -> sources.unreadKeys(keys).values().forEach(System.err::println)));
            serve(new Objects(running), sources);
        } catch (Throwable failure) {
            try {
                report(failure);
            } finally {
                Runtime.getRuntime().halt(1);
            }
        }
    }

    private static void serve(ApplicationObjects objects, SettingSources sources) throws IOException {
        if (objects.implementing(RouteSource.class).isEmpty()) return;
        Router router = Router.of(objects);
        log("configuration file: " + sources.fileDescription());
        new HttpHost(ListenerSettings.in(sources), router::dispatch, Launcher::log).start();
    }

    /** Application exceptions can fail to describe themselves, and the application can have replaced the streams. */
    private static void report(Throwable failure) {
        try {
            if (failure instanceof ConfigurationException invalid) invalid.lines().forEach(System.err::println);
            else failure.printStackTrace();
        } catch (Throwable broken) {
            System.err.println(failure.getClass().getName());
        }
        System.err.flush();
        System.out.flush();
    }

    private static void log(String message) { System.out.println("[jolt] " + message); }

    private record Objects(Object[] all) implements ApplicationObjects {
        @Override
        public <T> List<T> implementing(Class<T> type) {
            return Stream.of(all).filter(type::isInstance).map(type::cast).toList();
        }
    }
}
