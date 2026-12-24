package jolt.reload;

import jolt.lifecycle.ClosingGroup;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.SequencedMap;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Publishes the states of an application and closes the objects that no version uses any more. The lock is only held for
 * short steps, never while application code runs.
 */
final class ApplicationVersions<V> {
    /** The requests of one set of objects, which several states can share. */
    static final class Version {
        private int requests;
        /** What the next version does not contain, once there is one. */
        private ClosingGroup replaced;
    }

    private final Consumer<String> log;
    private final Object lock = new Object();
    private volatile ActiveState<V> current;
    /** Replaced versions, oldest first, which wait for their requests or for those of an earlier one. */
    private final Queue<Version> retired = new ArrayDeque<>();
    /** Groups that no request uses, in the order in which they are closed. */
    private final Queue<ClosingGroup> free = new ArrayDeque<>();
    /** Groups that have started and are within their limit. */
    private final Set<ClosingGroup> started = new LinkedHashSet<>();
    /** Whether a thread closes the free groups. */
    private boolean closing;
    private volatile boolean ended;

    ApplicationVersions(ActiveState<V> initial, Consumer<String> log) {
        this.current = initial;
        this.log = log;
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
        boolean startClosing;
        synchronized (lock) {
            requireNotEnded();
            state.layers().replace(previous.layers());
            current = state;
            previous.version().replaced = replaced;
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
        ClosingGroup.closeAtTheEnd(earlier, ClosingGroup.joined(remaining, log), log);
    }

    private void requireNotEnded() {
        if (ended) throw new IllegalStateException("the application has ended");
    }

    /**
     * An object can belong to several versions, so a version waits for all earlier ones, also if they have nothing to close.
     * Returns whether a thread must be started that closes the free groups.
     */
    private boolean collectFree() {
        while (!retired.isEmpty() && retired.element().requests == 0) {
            ClosingGroup group = retired.remove().replaced;
            if (!group.isEmpty()) free.add(group);
        }
        if (closing || free.isEmpty()) return false;
        closing = true;
        return true;
    }

    private void closeFreeElsewhere() {
        try {
            Thread.ofPlatform().daemon().name("jolt-close-replaced").inheritInheritableThreadLocals(false)
                    .start(this::closeFree);
        } catch (Throwable failure) {
            allowClosing();
            throw failure;
        }
    }

    private void closeFree() {
        try {
            for (Optional<ClosingGroup> group = startFree(); group.isPresent(); group = startFree()) close(group.get());
        } catch (Throwable failure) {
            allowClosing();
            throw failure;
        }
    }

    /** Marks the next free group as started. Without one, the calling thread must end. */
    private Optional<ClosingGroup> startFree() {
        synchronized (lock) {
            Optional<ClosingGroup> group = Optional.ofNullable(free.poll());
            group.ifPresentOrElse(started::add, () -> closing = false);
            return group;
        }
    }

    /** Lets the next free group start another thread. This one failed, for example because the JVM can create no more. */
    private void allowClosing() {
        synchronized (lock) { closing = false; }
    }

    /** Closes a group that is marked as started. After the end of the application, only that reports it. */
    private void close(ClosingGroup group) {
        long deadline = System.nanoTime() + ClosingGroup.LIMIT.toNanos();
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
        if (!reported) log.accept("ERROR closing takes longer than " + ClosingGroup.LIMIT.toSeconds() + " seconds: " + group.remaining());
    }
}
