package jolt.reload;

import jolt.lifecycle.ClosingGroup;
import jolt.lifecycle.EndLimits;

import java.lang.ref.WeakReference;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.SequencedMap;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Publishes the states of an application, closes the objects that no version uses any more, and reports modules whose
 * classloaders stay in memory then. The lock is only held for short steps, never while application code runs.
 */
final class ApplicationVersions<V> {
    /** The requests of one set of objects, which several states can share. */
    static final class Version {
        private int requests;
        /** The objects that the next version does not contain, once there is one. */
        private ClosingGroup replaced;
        /** The classloaders that it does not contain, by their modules. */
        private Map<String, WeakReference<ClassLoader>> replacedLoaders;
    }

    private static final Duration PAUSE_BETWEEN_COLLECTIONS = Duration.ofMillis(100);

    private final Duration closingLimit;
    private final Consumer<String> log;
    private final Object lock = new Object();
    private volatile ActiveState<V> current;
    /** Replaced versions, oldest first, which wait for their requests or for those of an earlier one. */
    private final Queue<Version> retired = new ArrayDeque<>();
    /** Groups that no request uses, in the order in which they are closed. */
    private final Queue<ClosingGroup> free = new ArrayDeque<>();
    /** Groups that have started and are within their limit. */
    private final Set<ClosingGroup> started = new LinkedHashSet<>();
    /** The classloaders that no request uses. */
    private final ReplacedLoaders loaders;
    /** Whether a thread closes the free groups and checks the classloaders. */
    private boolean closing;
    private volatile boolean ended;

    ApplicationVersions(ActiveState<V> initial, Duration closingLimit, Consumer<String> log) {
        this.current = initial;
        this.closingLimit = closingLimit;
        this.log = log;
        this.loaders = new ReplacedLoaders(ClassUnloading::request, PAUSE_BETWEEN_COLLECTIONS, this::ended, log);
    }

    ActiveState<V> current() { return current; }

    /** Whether nothing can be published any more. */
    boolean ended() { return ended; }

    /** Returns the current state, whose objects stay open until the caller leaves its version. */
    ActiveState<V> enter() {
        synchronized (lock) {
            requireNotEnded();
            current.version().requests++;
            return current;
        }
    }

    void leave(Version version) {
        boolean startClosing;
        synchronized (lock) {
            version.requests--;
            startClosing = collectFree();
        }
        if (startClosing) closeFreeElsewhere();
    }

    /** Publishes a state with the same objects. */
    void update(ActiveState<V> state) {
        if (state.version() != current.version()) throw new IllegalArgumentException("the state has other objects");
        synchronized (lock) {
            requireNotEnded();
            current = state;
        }
    }

    /** Publishes a state with other objects and closes those that it does not contain, after the requests that can use them. */
    void replace(ActiveState<V> state) {
        ActiveState<V> previous = current;
        ClosingGroup replaced = ClosingGroup.of(previous.layers().objectsWithout(state.layers()), log);
        Map<String, WeakReference<ClassLoader>> replacedLoaders = previous.layers().loadersWithout(state.layers());
        boolean startClosing;
        synchronized (lock) {
            requireNotEnded();
            state.layers().replace(previous.layers());
            current = state;
            previous.version().replaced = replaced;
            previous.version().replacedLoaders = replacedLoaders;
            retired.add(previous.version());
            startClosing = collectFree();
        }
        if (startClosing) closeFreeElsewhere();
    }

    /** Closes objects that were never published, and waits for them within the limit. */
    void closeRejected(SequencedMap<String, Object> objects) {
        ClosingGroup group = ClosingGroup.of(objects, log);
        synchronized (lock) {
            if (ended) return;
            started.add(group);
        }
        close(group);
    }

    /** Leaves the objects of a failed start to {@link #end}. */
    void keepUnpublished(SequencedMap<String, Object> objects) {
        synchronized (lock) {
            if (!ended) free.add(ClosingGroup.of(objects, log));
        }
    }

    /** Publishes nothing any more, and closes all objects within the limit. */
    void end() {
        List<ClosingGroup> earlier;
        List<ClosingGroup> remaining;
        synchronized (lock) {
            if (ended) return;
            ended = true;
            earlier = List.copyOf(started);
            remaining = new ArrayList<>(free);
            for (Version version : retired) remaining.add(version.replaced);
            remaining.add(ClosingGroup.of(current.layers().objectsInCreationOrder(), log));
            free.clear();
            retired.clear();
        }
        ClosingGroup.closeAtTheEnd(earlier, ClosingGroup.joined(remaining, log), closingLimit, log);
    }

    private void requireNotEnded() {
        if (ended) throw new IllegalStateException("the application has ended");
    }

    /**
     * An object can belong to several versions, so a version waits for all earlier ones, also if they have nothing to close.
     * Returns whether a thread must be started that closes the free groups or checks the classloaders.
     */
    private boolean collectFree() {
        boolean released = false;
        while (!retired.isEmpty() && retired.element().requests == 0) {
            Version version = retired.remove();
            if (!version.replaced.isEmpty()) free.add(version.replaced);
            loaders.release(version.replacedLoaders);
            released = true;
        }
        if (closing || free.isEmpty() && !(released && loaders.isDue())) return false;
        closing = true;
        return true;
    }

    private void closeFreeElsewhere() {
        try {
            Thread.ofPlatform().daemon().name("jolt-close-replaced").inheritInheritableThreadLocals(false)
                    .start(this::closeFree);
        } catch (Throwable failure) {
            // Without a check, only a report is missing.
            if (allowClosing()) throw failure;
        }
    }

    private void closeFree() {
        try {
            do closeGroups(); while (checkLoaders());
        } catch (Throwable failure) {
            allowClosing();
            throw failure;
        }
    }

    /** A separate method, because its local variables could keep replaced objects reachable during a check. */
    private void closeGroups() {
        for (Optional<ClosingGroup> group = startFree(); group.isPresent(); group = startFree()) close(group.get());
    }

    /** Checks the classloaders if that is due and no group waits. If nothing was left to do, the calling thread must end. */
    private boolean checkLoaders() {
        synchronized (lock) {
            if (!free.isEmpty()) return true;
            closing = !ended && loaders.isDue();
            if (!closing) return false;
            loaders.note();
        }
        loaders.check();
        return true;
    }

    /** Marks the next free group as started. */
    private Optional<ClosingGroup> startFree() {
        synchronized (lock) {
            Optional<ClosingGroup> group = Optional.ofNullable(free.poll());
            group.ifPresent(started::add);
            return group;
        }
    }

    /**
     * Lets the next free group start another thread. This one failed, for example because the JVM can create no more. Returns
     * whether groups wait.
     */
    private boolean allowClosing() {
        synchronized (lock) {
            closing = false;
            return !free.isEmpty();
        }
    }

    /** Closes a group that is marked as started. After the end of the application, only that reports it. */
    private void close(ClosingGroup group) {
        long deadline = System.nanoTime() + closingLimit.toNanos();
        boolean closed = false;
        boolean reported;
        try {
            group.start();
            closed = group.awaitUntil(deadline);
        } finally {
            synchronized (lock) {
                started.remove(group);
                reported = closed || ended;
            }
        }
        if (!reported) log.accept("ERROR closing takes longer than " + EndLimits.inSeconds(closingLimit) + ": " + group.remaining());
    }
}
