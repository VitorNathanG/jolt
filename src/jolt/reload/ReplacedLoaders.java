package jolt.reload;

import java.lang.ref.WeakReference;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Reports modules of which several replaced classloaders stay in memory. Callers must guard all methods with one lock, except
 * {@link #check}, which one thread at a time calls after {@link #note} and which takes long.
 */
final class ReplacedLoaders {
    /** Fewer can still be in use for a moment, and do little harm. */
    private static final int REPORTED = 3;

    private record Loader(String module, WeakReference<ClassLoader> reference) {
        boolean isFreed() { return reference.refersTo(null); }
    }

    private final BooleanSupplier collection;
    private final Duration pause;
    private final BooleanSupplier ended;
    private final Consumer<String> log;
    /** Released since the last check. */
    private final List<Loader> released = new ArrayList<>();
    /** Those that a check has counted or will count next. */
    private final List<Loader> noted = new ArrayList<>();
    /** The result of the previous check: the classloaders in memory for each module. */
    private SortedMap<String, Integer> previous = new TreeMap<>();

    /**
     * The collection returns whether the JVM frees classloaders. The pause before a second one lets reloads, requests and
     * cleaning actions end that still use a classloader.
     */
    ReplacedLoaders(BooleanSupplier collection, Duration pause, BooleanSupplier ended, Consumer<String> log) {
        this.collection = collection;
        this.pause = pause;
        this.ended = ended;
        this.log = log;
    }

    /** Adds classloaders by their modules, which no version of the application uses any more. */
    void release(Map<String, WeakReference<ClassLoader>> loaders) {
        loaders.forEach((module, reference) -> released.add(new Loader(module, reference)));
    }

    /** Whether a module has enough classloaders in memory that no check has noted. Forgets those that are freed. */
    boolean isDue() {
        released.removeIf(Loader::isFreed);
        return inMemory(released).values().stream().anyMatch(count -> count >= REPORTED);
    }

    /** Lets the next check count all released classloaders. */
    void note() {
        noted.addAll(released);
        released.clear();
    }

    /** Requests one collection, and a second one if there seems to be something to report. */
    void check() {
        if (!collection.getAsBoolean()) return;
        SortedMap<String, Integer> remaining = remaining();
        if (isReported(remaining)) {
            if (!pause() || ended.getAsBoolean() || !collection.getAsBoolean()) return;
            remaining = remaining();
            if (ended.getAsBoolean()) return;
            if (isReported(remaining)) report(remaining);
        }
        previous = remaining;
    }

    private SortedMap<String, Integer> remaining() {
        noted.removeIf(Loader::isFreed);
        return inMemory(noted);
    }

    private static SortedMap<String, Integer> inMemory(List<Loader> loaders) {
        SortedMap<String, Integer> counts = new TreeMap<>();
        for (Loader loader : loaders) counts.merge(loader.module(), 1, Integer::sum);
        return counts;
    }

    private boolean isReported(Map<String, Integer> remaining) {
        return remaining.entrySet().stream()
                .anyMatch(module -> module.getValue() >= REPORTED && module.getValue() > previous.getOrDefault(module.getKey(), 0));
    }

    private void report(SortedMap<String, Integer> remaining) {
        String modules = remaining.entrySet().stream().filter(module -> module.getValue() >= REPORTED)
                .map(module -> module.getKey() + " (" + module.getValue() + " versions)").collect(Collectors.joining(", "));
        log.accept("ERROR replaced versions of modules are still in memory: " + modules + ". Something still refers to them,"
                + " not necessarily in these modules: for example a running thread, or a listener or an entry in a provided"
                + " resource or in a module that was not recreated. End or remove it in close, or do not store it there."
                + " Then restart Jolt to free them");
    }

    /** Returns false if the thread was interrupted. */
    private boolean pause() {
        try {
            Thread.sleep(pause);
            return true;
        } catch (InterruptedException e) {
            return false;
        }
    }
}
