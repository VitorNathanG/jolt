package jolt.lifecycle;

import java.time.Duration;
import java.util.function.Consumer;

/**
 * Starts and ends the application of this JVM. Either the start fails or the process ends in another way, such as by a signal
 * during the start: what happens first decides about the status and about what is reported.
 */
public final class ApplicationProcess {
    /** Starts the application or fails. */
    @FunctionalInterface
    public interface Start {
        void run() throws Throwable;
    }

    /** Stops accepting requests, and returns whether those that ran have ended within the limit. */
    @FunctionalInterface
    public interface ServerStop {
        boolean stop(Duration limit);
    }

    private final Consumer<Throwable> report;
    private final Consumer<Duration> close;
    private final Consumer<String> log;
    /** Not guarded by the lock, which is held while the server starts and writes to the output, which can block. */
    private volatile EndLimits limits = EndLimits.DEFAULT;
    private boolean failed;
    private boolean ending;
    /** Does nothing without a server. */
    private ServerStop serverStop = _ -> true;

    /**
     * The first action reports the failure of a start. The second closes the created objects within the limit that it gets,
     * after a failure and at an ordinary end.
     */
    public ApplicationProcess(Consumer<Throwable> report, Consumer<Duration> close, Consumer<String> log) {
        this.report = report;
        this.close = close;
        this.log = log;
    }

    /**
     * Runs the start in this thread. After a failure the process ends with status 1. It does not wait for threads and
     * shutdown hooks of the application, which may never finish.
     */
    public void start(Start start) {
        try {
            Runtime.getRuntime().addShutdownHook(new Thread(this::endWithinLimit));
        } catch (IllegalStateException alreadyEnding) {
            return;
        }
        try {
            start.run();
        } catch (Throwable failure) {
            fail(failure);
        }
    }

    /** Replaces the default limits. Must be called before any object is created. An end that has begun keeps its limits. */
    public void limitEnd(EndLimits limits) { this.limits = limits; }

    /** Starts a server, unless the process already ends. */
    public synchronized void serve(Runnable serverStart, ServerStop stop) {
        if (ending) return;
        serverStart.run();
        serverStop = stop;
    }

    private void fail(Throwable failure) {
        boolean fatal = Failures.isFatal(failure);
        synchronized (this) {
            if (ending && !fatal) return;
            failed = true;
        }
        try {
            try {
                report(failure);
            } finally {
                if (!fatal) close.accept(limits.closing());
            }
        } finally {
            halt();
        }
    }

    /** Ends the process as failed, without its hooks. The application can have replaced the streams with ones that keep text. */
    static void halt() {
        try {
            System.err.flush();
            System.out.flush();
        } finally {
            Runtime.getRuntime().halt(1);
        }
    }

    /** Application exceptions can fail to describe themselves. */
    private void report(Throwable failure) {
        try {
            report.accept(failure);
        } catch (Throwable broken) {
            System.err.println(failure.getClass().getName());
        }
    }

    private void endWithinLimit() {
        EndLimits taken = limits;
        try {
            Thread.ofPlatform().daemon().name("jolt-end").start(() -> end(taken)).join(taken.end());
        } catch (InterruptedException e) {
            // Only the limit is shorter then.
        }
    }

    private void end(EndLimits limits) {
        ServerStop stop;
        boolean startFailed;
        synchronized (this) {
            ending = true;
            startFailed = failed;
            stop = serverStop;
        }
        if (startFailed) {
            awaitHalt(limits.halt());
            return;
        }
        try {
            if (!stop.stop(limits.requests()))
                log.accept("ERROR requests take longer than " + EndLimits.inSeconds(limits.requests()));
        } finally {
            close.accept(limits.closing());
        }
    }

    /** The thread of the start halts the process, unless the output blocks. */
    private static void awaitHalt(Duration limit) {
        try {
            Thread.sleep(limit);
        } catch (InterruptedException e) {
            // Only the limit is shorter then.
        } finally {
            Runtime.getRuntime().halt(1);
        }
    }
}
