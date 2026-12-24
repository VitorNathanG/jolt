package jolt.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.SequencedMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class ClosingGroupTest {
    private static final String NAME = ClosingGroupTest.class.getName();

    private final List<String> log = new CopyOnWriteArrayList<>();

    /** The objects by the names of their classes. */
    private ClosingGroup groupOf(Object... objects) {
        SequencedMap<String, Object> named = new LinkedHashMap<>();
        for (Object object : objects) named.put(object.getClass().getName(), object);
        return ClosingGroup.of(named, log::add);
    }

    private static long in(long milliseconds) { return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(milliseconds); }

    private static final class Last implements AutoCloseable {
        private volatile boolean interrupted = true;

        @Override
        public void close() { interrupted = Thread.currentThread().isInterrupted(); }
    }

    private static final class Interrupted implements AutoCloseable {
        @Override
        public void close() {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("broken");
        }
    }

    private static final class Recursive implements AutoCloseable {
        @Override
        public void close() { throw new StackOverflowError(); }
    }

    private static final class Indescribable implements AutoCloseable {
        private static final class Failure extends RuntimeException {
            private static final long serialVersionUID = 1;

            @Override
            public String toString() { throw new AssertionError("no description"); }
        }

        @Override
        public void close() { throw new Failure(); }
    }

    private static final class Blocked implements AutoCloseable {
        private final CountDownLatch proceed = new CountDownLatch(1);

        @Override
        public void close() {
            try {
                proceed.await();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    @Test
    void failuresDoNotAffectTheNextObject() {
        Last last = new Last();
        ClosingGroup group = groupOf(last, "not closeable", new Interrupted(), new Recursive(), new Indescribable());

        group.start();

        assertTrue(group.awaitUntil(in(10_000)));
        assertFalse(last.interrupted);
        assertEquals(List.of("ERROR closing " + NAME + "$Indescribable: " + NAME + "$Indescribable$Failure",
                "ERROR closing " + NAME + "$Recursive: java.lang.StackOverflowError",
                "ERROR closing " + NAME + "$Interrupted: java.lang.IllegalStateException: broken",
                "closed: [" + NAME + "$Indescribable, " + NAME + "$Recursive, " + NAME + "$Interrupted, " + NAME + "$Last]"), log);
    }

    @Test
    void groupContinuesAfterTheLimitOfAnInterruptedWait() {
        Blocked blocked = new Blocked();
        ClosingGroup group = groupOf(new Last(), blocked);
        group.start();
        long start = System.nanoTime();

        Thread.currentThread().interrupt();
        boolean ended = group.awaitUntil(in(200));

        assertTrue(Thread.interrupted());
        assertFalse(ended);
        assertTrue(System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(200));
        assertEquals(NAME + "$Blocked is still closing, not closed yet: [" + NAME + "$Last]", group.remaining());
        blocked.proceed.countDown();
        assertTrue(group.awaitUntil(in(10_000)));
        assertEquals(List.of("closed: [" + NAME + "$Blocked, " + NAME + "$Last]"), log);
    }

    @Test
    void lastGroupStartsAfterTheEarlierOnes() throws InterruptedException {
        Blocked blocked = new Blocked();
        ClosingGroup earlier = groupOf(blocked);
        earlier.start();
        Thread end = Thread.ofPlatform().daemon().start(() ->
                ClosingGroup.closeAtTheEnd(List.of(earlier), groupOf(new Last()), Duration.ofSeconds(10), log::add));

        assertFalse(end.join(Duration.ofMillis(100)));
        assertEquals(List.of(), log);
        blocked.proceed.countDown();

        assertTrue(end.join(Duration.ofSeconds(10)));
        assertEquals(List.of("closed: [" + NAME + "$Blocked]", "closed: [" + NAME + "$Last]"), log);
    }
}
