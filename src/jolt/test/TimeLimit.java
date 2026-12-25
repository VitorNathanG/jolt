package jolt.test;

import java.util.function.Consumer;

/** Interrupts a thread that needs too long. It cannot be stopped, so if this does not help, the process has to end. */
final class TimeLimit {
    /** The time for a test to end after it was interrupted, with its teardowns. */
    static final int GRACE_SECONDS = 1;

    private final int seconds;
    private final long start = System.nanoTime();
    private final Thread test = Thread.currentThread();
    private boolean ended;
    private boolean expired;
    /** Whether the process is about to end, so that the test must not go on. */
    private boolean endless;

    private TimeLimit(int seconds) { this.seconds = seconds; }

    /**
     * Runs a test in this thread. It fails if its time expired, however it ends. If it does not end after the interruption, the
     * receiver gets the description of the problem in another thread, and must end the process.
     */
    static void run(int seconds, TestCall call, String runner, Consumer<String> endless) throws Throwable {
        if (seconds == 0) {
            call.run();
            return;
        }
        TimeLimit limit = new TimeLimit(seconds);
        Thread.ofPlatform().daemon().name("jolt-test-limit").start(() -> limit.watch(runner, endless));
        Throwable failure = null;
        try {
            call.run();
        } catch (Throwable thrown) {
            failure = thrown;
        }
        if (limit.end()) {
            AssertionError expired = new AssertionError(limit.message());
            if (failure != null) expired.addSuppressed(failure);
            throw expired;
        }
        if (failure != null) throw failure;
    }

    private String message() { return "took longer than " + seconds + (seconds == 1 ? " second" : " seconds"); }

    /** Returns whether the time expired. An interruption must not reach the next test. */
    private synchronized boolean end() {
        while (endless) waitForTheEndOfTheProcess();
        ended = true;
        // The watching thread can be late.
        expired |= System.nanoTime() - start > seconds * 1_000_000_000L;
        notifyAll();
        if (expired) Thread.interrupted();
        return expired;
    }

    private void waitForTheEndOfTheProcess() {
        try {
            wait();
        } catch (InterruptedException e) {
            // It is the one of the limit.
        }
    }

    private void watch(String runner, Consumer<String> endless) {
        try {
            synchronized (this) {
                if (waitForEnd(start, seconds)) return;
                expired = true;
                test.interrupt();
                if (waitForEnd(System.nanoTime(), GRACE_SECONDS)) return;
                this.endless = true;
            }
            endless.accept(message() + " and did not end when it was interrupted\n" + FailureText.of(test.getStackTrace(), runner));
        } catch (InterruptedException e) {
            throw new IllegalStateException("nothing interrupts this thread", e);
        }
    }

    private synchronized boolean waitForEnd(long from, int seconds) throws InterruptedException {
        long deadline = from + seconds * 1_000_000_000L;
        for (long left = deadline - System.nanoTime(); !ended && left > 0; left = deadline - System.nanoTime())
            wait(left / 1_000_000 + 1);
        return ended;
    }
}
