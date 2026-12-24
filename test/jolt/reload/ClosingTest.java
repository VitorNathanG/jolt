package jolt.reload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URISyntaxException;
import java.nio.file.Files;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Objects that a reload or the end of the engine closes. */
@Execution(ExecutionMode.CONCURRENT)
class ClosingTest extends EngineTest {
    /** A service with a version, which decides whether a reload recreates it, and a method, which does not. */
    private static final String PART = """
            package %1$s;
            @jolt.api.Service public final class Part implements AutoCloseable {
                private final String version = "1";
                public void close() {}
            }
            """;

    /** Lets a test wait for another object and lets that one continue. */
    private static final String GATE = """
            package gate;
            import java.util.*;
            import java.util.concurrent.*;
            @jolt.api.Service public final class Gate implements java.util.function.Supplier<List<Object>> {
                public final Semaphore entered = new Semaphore(0);
                public final Semaphore proceed = new Semaphore(0);
                public final Queue<String> closed = new ConcurrentLinkedQueue<>();
                public List<Object> get() { return List.of(entered, proceed, closed); }
            }
            """;

    private static final String LOWER = """
            package slow;
            @jolt.api.Service public final class Lower implements AutoCloseable { public void close() {} }
            """;

    /** Only the first version waits when it is closed. */
    private static final String SLOW = """
            package slow;
            @jolt.api.Service public final class Slow implements AutoCloseable {
                private final gate.Gate gate;
                private final String version = "1";
                public Slow(gate.Gate gate, Lower lower) { this.gate = gate; }
                public void close() throws InterruptedException {
                    if (!version.equals("1")) return;
                    gate.entered.release();
                    gate.proceed.acquire();
                }
            }
            """;

    /** A reload that changes only the setting compiles nothing. */
    private static final String OTHER = """
            package other;
            @jolt.api.Service public final class Other implements AutoCloseable {
                private final gate.Gate gate;
                private final Version version;
                public Other(gate.Gate gate, Version version) { this.gate = gate; this.version = version; }
                public void close() { gate.closed.add("other " + version.number()); }
            }
            """;

    private static final String VERSION = """
            package other;
            @jolt.api.Config("other") public record Version(@jolt.api.Default("1") int number) {}
            """;

    /** Longer than two reloads without compilation take on a computer that runs other tests. */
    private static final Duration SHORT_LIMIT = Duration.ofSeconds(2);

    private ReloadEngine<Map<String, Supplier<?>>> application;

    @BeforeEach
    void createApplication() throws URISyntaxException { application = newEngine(EngineTest::byClassName); }

    private void reload(String outcome) throws Exception { reloadElsewhere(application, outcome); }

    private List<?> gate() throws Throwable {
        return (List<?>) application.use(view -> view.get("gate.Gate").get());
    }

    private static void await(Semaphore semaphore) throws InterruptedException {
        assertTrue(semaphore.tryAcquire(LIMIT_SECONDS, TimeUnit.SECONDS));
    }

    private void awaitLine(String line) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LIMIT_SECONDS);
        while (!log.contains(line)) {
            assertTrue(System.nanoTime() < deadline, log::toString);
            Thread.sleep(5);
        }
    }

    @Test
    void replacedAndRemovedObjectsAreClosedOnceBeforeTheOnesTheyNeed() throws Throwable {
        write("base/Part.java", PART.formatted("base"));
        write("store/Limit.java", """
                package store;
                @jolt.api.Config("store") public record Limit(@jolt.api.Default("1") int value) implements AutoCloseable {
                    public void close() {}
                }
                """);
        String store = """
                package store;
                @jolt.api.Service public final class Store implements AutoCloseable {
                    private final String version = "1";
                    public Store(Limit limit) {}
                    public void close() {}
                }
                """;
        write("store/Store.java", store);
        write("web/Page.java", """
                package web;
                @jolt.api.Service public final class Page implements AutoCloseable {
                    public Page(store.Store store) {}
                    public void close() {}
                }
                """);
        application.initialize();

        write("base/Part.java", PART.formatted("base").replace("close() {}", "close() { int edited = 1; }"));
        reload("tier-1");
        write("store/Store.java", store.replace("\"1\"", "\"2\""));
        reload("tier-2");
        awaitClosings(1);
        for (String file : List.of("store/Limit.java", "store/Store.java", "web/Page.java")) delete(file);
        reload("tier-2");
        awaitClosings(2);
        application.end();

        assertEquals(List.of("closed: [web.Page, store.Store]", "closed: [web.Page, store.Store]", "closed: [base.Part]"),
                closings());
    }

    /** The consumer is older than the implementation and in a lower module. */
    @Test
    void preservedConsumerIsClosedBeforeItsRecreatedImplementations() throws Throwable {
        write("base/Port.java", "package base; public interface Port {}");
        write("base/Task.java", "package base; public interface Task {}");
        write("base/Caller.java", """
                package base;
                @jolt.api.Service public final class Caller implements AutoCloseable {
                    public Caller(Port port) {}
                    public void close() {}
                }
                """);
        write("base/Runner.java", """
                package base;
                @jolt.api.Service public final class Runner implements AutoCloseable {
                    public Runner(java.util.List<Task> tasks) {}
                    public void close() {}
                }
                """);
        write("upper/Part.java", PART.formatted("upper").replace("implements ", "implements base.Port, "));
        write("work/Part.java", PART.formatted("work").replace("implements ", "implements base.Task, "));
        application.initialize();
        write("upper/Part.java", PART.formatted("upper").replace("implements ", "implements base.Port, ")
                .replace("\"1\"", "\"2\""));
        write("work/Part.java", PART.formatted("work").replace("implements ", "implements base.Task, ")
                .replace("\"1\"", "\"2\""));
        reload("tier-2");
        awaitClosings(1);

        application.end();

        assertEquals(List.of("closed: [work.Part, upper.Part]", "closed: [base.Runner, work.Part, base.Caller, upper.Part]"),
                closings());
    }

    /** The first version that recreates something has nothing to close, but its requests can use what a later one replaces. */
    @Test
    void requestDelaysTheClosingOfItsOwnAndLaterVersions() throws Throwable {
        String plain = "package plain; @jolt.api.Service public final class Plain { private final String version = \"1\"; }";
        write("plain/Plain.java", plain);
        write("first/Part.java", PART.formatted("first"));
        write("second/Part.java", PART.formatted("second"));
        application.initialize();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch proceed = new CountDownLatch(1);

        FutureTask<Object> newest = application.use(_ -> {
            write("first/Part.java", PART.formatted("first").replace("close() {}", "close() { int edited = 1; }"));
            reload("tier-1");
            Files.writeString(settingsFile(), "unrelated=1\n");
            reload("no-change");
            write("plain/Plain.java", plain.replace("\"1\"", "\"2\""));
            reload("tier-2");
            write("first/Part.java", PART.formatted("first").replace("\"1\"", "\"2\""));
            reload("tier-2");
            write("second/Part.java", PART.formatted("second").replace("\"1\"", "\"2\""));
            reload("tier-2");
            FutureTask<Object> request = start(() -> {
                try {
                    return application.use(_ -> {
                        entered.countDown();
                        return proceed.await(LIMIT_SECONDS, TimeUnit.SECONDS);
                    });
                } catch (Throwable e) {
                    throw new AssertionError(e);
                }
            });
            assertTrue(entered.await(LIMIT_SECONDS, TimeUnit.SECONDS));
            Thread.sleep(200);
            assertEquals(List.of(), closings());
            return request;
        });

        awaitClosings(2);
        assertEquals(List.of("closed: [first.Part]", "closed: [second.Part]"), closings());
        assertFalse(newest.isDone());
        proceed.countDown();
        result(newest);
    }

    private void startWithABlockedClosing() throws Throwable {
        write("gate/Gate.java", GATE);
        write("slow/Lower.java", LOWER);
        write("slow/Slow.java", SLOW);
        write("other/Other.java", OTHER);
        write("other/Version.java", VERSION);
        application = newEngine(EngineTest::byClassName, SHORT_LIMIT);
        application.initialize();
        write("slow/Slow.java", SLOW.replace("version = \"1\"", "version = \"2\""));
        reload("tier-2");
        await((Semaphore) gate().getFirst());
    }

    @Test
    void blockedClosingDelaysOnlyTheNextGroupWithinItsLimit() throws Throwable {
        write("bad/Part.java", PART.formatted("bad"));
        write("bad/Broken.java", """
                package bad;
                @jolt.api.Config("bad") public record Broken(@jolt.api.Default("false") boolean fails) {}
                """);
        write("bad/Failing.java", """
                package bad;
                @jolt.api.Service public final class Failing {
                    public Failing(Part part, Broken broken) {
                        if (broken.fails()) throw new IllegalStateException("not this version");
                    }
                }
                """);
        startWithABlockedClosing();
        String tooLong = "ERROR closing takes longer than 2 seconds: slow.Slow is still closing, not closed yet: [slow.Lower]";

        Files.writeString(settingsFile(), "other.number=2\n");
        reload("tier-2");
        Files.writeString(settingsFile(), "other.number=2\nbad.fails=true\n");
        reload("reload-error");
        List<?> gate = gate();
        assertEquals(List.of("closed: [bad.Part]"), closings());
        assertFalse(log.contains(tooLong), log::toString);

        awaitLine(tooLong);
        awaitClosings(2);
        ((Semaphore) gate.get(1)).release();
        awaitClosings(3);
        assertEquals(List.of("closed: [bad.Part]", "closed: [other.Other]", "closed: [slow.Slow, slow.Lower]"), closings());
    }

    @Test
    void endClosesTheGroupsThatWaitForABlockedOne() throws Throwable {
        startWithABlockedClosing();
        Files.writeString(settingsFile(), "other.number=2\n");
        reload("tier-2");
        List<?> gate = gate();

        application.end();

        assertEquals(List.of("other 1", "other 2"), List.copyOf((java.util.Collection<?>) gate.getLast()));
        assertEquals(List.of("closed: [other.Other, slow.Slow, slow.Lower, other.Other]"), closings());
        assertEquals(List.of("ERROR the process ends before closing is complete: slow.Slow is still closing,"
                + " not closed yet: [slow.Lower]"), log.stream().filter(line -> line.startsWith("ERROR ")).toList());
        ((Semaphore) gate.get(1)).release();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rejectedCandidateIsClosedBeforeItsReasonIsLogged(boolean component) throws Throwable {
        application = newEngine(objects -> {
            if (!objects.implementing(Comparable.class).isEmpty()) throw new IllegalStateException("not this version");
            return Map.of();
        });
        write("base/Part.java", PART.formatted("base"));
        write("upper/Part.java", PART.formatted("upper"));
        application.initialize();

        write("upper/Part.java", PART.formatted("upper").replace("\"1\"", "\"2\""));
        write("upper/Last.java", """
                package upper;
                @jolt.api.Service public final class Last implements Comparable<Last> {
                    public Last(Part part) { %s }
                    public int compareTo(Last other) { return 0; }
                }
                """.formatted(component ? "" : "throw new IllegalStateException(\"not this version\");"));
        reload("reload-error");

        assertRejectedFor("not this version");
        assertEquals(List.of("closed: [upper.Part]"), closings());
        assertTrue(log.indexOf("closed: [upper.Part]") + 1 == log.indexOf(log.stream()
                .filter(line -> line.startsWith("ERROR during reload: ")).findFirst().orElseThrow()), log::toString);
    }

    @Test
    void endDoesNotWaitForAReloadWhichThenPublishesNothing() throws Throwable {
        write("gate/Gate.java", GATE);
        write("base/Part.java", PART.formatted("base"));
        application.initialize();
        List<?> gate = gate();
        Semaphore entered = (Semaphore) gate.getFirst();
        Semaphore proceed = (Semaphore) gate.get(1);
        String waiting = """
                package upper;
                @jolt.api.Service public final class Waiting implements AutoCloseable {
                    public void close() {}
                    public Waiting(gate.Gate gate) throws InterruptedException {
                        gate.entered.release();
                        gate.proceed.tryAcquire(60, java.util.concurrent.TimeUnit.SECONDS);
                    }
                }
                """;
        write("upper/Waiting.java", waiting);
        FutureTask<Void> reload = start(() -> {
            application.reload();
            return null;
        });
        await(entered);

        elsewhere(() -> {
            application.end();
            return null;
        });
        assertEquals(List.of("closed: [base.Part]"), closings());
        proceed.release();
        result(reload);

        assertRejectedFor("ended");
        Thread.sleep(50);
        assertEquals(List.of("closed: [base.Part]"), closings());
        assertThrows(IllegalStateException.class, () -> application.use(_ -> null));
        write("upper/Waiting.java", waiting.replace("60", "61"));
        elsewhere(() -> {
            application.reload();
            return null;
        });
        assertEquals(0, entered.availablePermits());
        assertEquals(List.of("closed: [base.Part]"), closings());
    }
}
