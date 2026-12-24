package jolt.lifecycle;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.SequencedMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Objects that are closed once, one after the other. It refers to no object without the interface {@link AutoCloseable}. */
public final class ClosingGroup {
    /** How long others wait for a group. It continues afterwards. */
    public static final Duration LIMIT = Duration.ofSeconds(4);
    /** How long the last group waits for earlier ones, which can use its objects. */
    private static final Duration LIMIT_BEFORE_THE_LAST = Duration.ofSeconds(2);

    private record Named(String name, AutoCloseable object) {}

    private final List<Named> objects;
    private final Consumer<String> log;
    private final CountDownLatch ended = new CountDownLatch(1);
    /** The index of the object that is being closed. */
    private volatile int current;

    private ClosingGroup(List<Named> objects, Consumer<String> log) {
        this.objects = objects;
        this.log = log;
    }

    /**
     * The objects by their names are in the order of their creation, each after those that it needs, and are closed in the
     * reverse.
     */
    public static ClosingGroup of(SequencedMap<String, ?> objects, Consumer<String> log) {
        List<Named> closeable = new ArrayList<>();
        objects.reversed().forEach((name, object) -> {
            if (object instanceof AutoCloseable found) closeable.add(new Named(name, found));
        });
        return new ClosingGroup(closeable, log);
    }

    /** One group with the objects of all, in this order. None of them may have started. */
    public static ClosingGroup joined(List<ClosingGroup> groups, Consumer<String> log) {
        return new ClosingGroup(groups.stream().flatMap(group -> group.objects.stream()).toList(), log);
    }

    public boolean isEmpty() { return objects.isEmpty(); }

    /** Closes the objects in another thread. Must be called once. */
    public void start() {
        if (isEmpty()) ended.countDown();
        // The thread must not keep the context of a request or the classloader of a caller.
        else Thread.ofPlatform().daemon().name("jolt-close").inheritInheritableThreadLocals(false).start(this::closeAll);
    }

    /** Waits until all objects are closed or a time of {@link System#nanoTime} is reached, also if the thread is interrupted. */
    public boolean awaitUntil(long deadline) {
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    return ended.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /** Tells which objects are not closed yet, if the group has started and not ended. */
    public String remaining() {
        int index = current;
        return objects.get(index).name() + " is still closing, not closed yet: " + namesOf(objects.subList(index + 1, objects.size()));
    }

    /**
     * Closes the last group of a process after those that have started, and waits for all of them at most for the limit. The
     * last one does not wait for the others until the limit, because its own objects need time too.
     */
    public static void closeAtTheEnd(Collection<ClosingGroup> started, ClosingGroup last, Consumer<String> log) {
        long now = System.nanoTime();
        long deadline = now + LIMIT.toNanos();
        for (ClosingGroup group : started) group.awaitUntil(now + LIMIT_BEFORE_THE_LAST.toNanos());
        last.start();
        List<ClosingGroup> all = new ArrayList<>(started);
        all.add(last);
        for (ClosingGroup group : all)
            if (!group.awaitUntil(deadline))
                log.accept("ERROR the process ends before closing is complete: " + group.remaining());
    }

    private void closeAll() {
        try {
            for (int index = 0; index < objects.size(); index++) {
                current = index;
                close(objects.get(index));
            }
            log.accept("closed: " + namesOf(objects));
        } finally {
            ended.countDown();
        }
    }

    private void close(Named object) {
        try {
            object.object().close();
        } catch (Throwable failure) {
            if (Failures.isFatal(failure)) halt(object, failure);
            report(object, failure);
        } finally {
            // An interruption is meant for this object only.
            Thread.interrupted();
        }
    }

    private void report(Named object, Throwable failure) {
        try {
            log.accept("ERROR closing " + object.name() + ": " + Failures.describe(failure));
        } catch (Throwable broken) {
            // The other objects are closed also if the application replaced the output with one that fails.
            if (Failures.isFatal(broken)) halt(object, broken);
        }
    }

    private void halt(Named object, Throwable fatal) {
        try {
            log.accept("FATAL closing " + object.name() + ": " + fatal.getClass().getName());
        } finally {
            ApplicationProcess.halt();
        }
    }

    private static String namesOf(List<Named> objects) { return objects.stream().map(Named::name).toList().toString(); }
}
