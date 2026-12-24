package jolt.reload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.lang.ref.WeakReference;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Requests that run during a reload. The preserved module plugins describes what its references lead to. Its text comes from
 * the module alpha, and its plugins from beta and gamma.
 */
class ConcurrentRequestTest extends EngineTest {
    private static final String HOST = """
            package plugins;
            import java.util.List;
            import java.util.function.Supplier;
            @jolt.api.Service public final class Host implements Supplier<String> {
                private final Text text;
                private final List<Plugin> plugins;
                private final List<Extra> extras;
                public Host(Text text, List<Plugin> plugins, List<Extra> extras) {
                    this.text = text;
                    this.plugins = plugins;
                    this.extras = extras;
                }
                public String get() {
                    return "host " + text.text() + " " + plugins.stream().map(Plugin::name).toList() + " " + extras.size();
                }
            }
            """;

    private static final String ALPHA = """
            package alpha;
            @jolt.api.Service public final class Alpha implements plugins.Text, java.util.function.Supplier<String> {
                private final String text = "a1";
                public String text() { return text; }
                public String get() { return text; }
            }
            """;

    private static final String CLOSEABLE_ALPHA = ALPHA.replace("implements ", "implements AutoCloseable, ")
            .replace("public String text()", "public void close() {} public String text()");

    private static final String PLUGIN = """
            package %1$s;
            @jolt.api.Service public final class Named implements plugins.Plugin {
                private final String name = "%2$s";
                public String name() { return name; }
            }
            """;

    /** Its constructor waits for the test and then fails. */
    private static final String WAITING_ALPHA = """
            package alpha;
            import java.util.concurrent.TimeUnit;
            @jolt.api.Service public final class Alpha implements plugins.Text {
                public Alpha(gate.Gate gate) throws InterruptedException {
                    gate.entered.release();
                    gate.proceed.tryAcquire(60, TimeUnit.SECONDS);
                    throw new IllegalStateException("not this version");
                }
                public String text() { return "a2"; }
            }
            """;

    private ReloadEngine<Map<String, Supplier<?>>> application;

    @BeforeEach
    void createApplication() throws URISyntaxException { application = newEngine(ConcurrentRequestTest::byClassName); }

    private void startApplication() throws Throwable {
        write("plugins/Text.java", "package plugins; public interface Text { String text(); }");
        write("plugins/Plugin.java", "package plugins; public interface Plugin { String name(); }");
        write("plugins/Extra.java", "package plugins; public interface Extra {}");
        write("plugins/Host.java", HOST);
        write("alpha/Alpha.java", ALPHA);
        write("beta/Named.java", PLUGIN.formatted("beta", "b1"));
        write("gamma/Named.java", PLUGIN.formatted("gamma", "c1"));
        application.initialize();
        assertEquals("host a1 [b1, c1] 0", describe());
    }

    /** What a new request sees. */
    private String describe() {
        try {
            return application.use(view -> description(view));
        } catch (Throwable e) {
            throw new AssertionError("request failed: " + log, e);
        }
    }

    private static String description(Map<String, Supplier<?>> view) { return (String) view.get("plugins.Host").get(); }

    private void reloadElsewhere(String outcome) throws Exception { reloadElsewhere(application, outcome); }

    @Test
    void requestKeepsItsVersionAcrossReloads() throws Throwable {
        startApplication();

        application.use(view -> {
            delete("gamma/Named.java");
            reloadElsewhere("tier-2");
            assertVersions(view, "host a1 [b1] 0");

            write("alpha/Alpha.java", ALPHA.replace("a1", "a2"));
            reloadElsewhere("tier-2");
            assertVersions(view, "host a2 [b1] 0");

            write("alpha/Alpha.java", ALPHA.replace("a1", "a3"));
            write("beta/Named.java", PLUGIN.formatted("beta", "b3"));
            write("delta/More.java", "package delta; @jolt.api.Service public final class More implements plugins.Extra {}");
            reloadElsewhere("tier-2");
            assertVersions(view, "host a3 [b3] 1");
            return null;
        });
    }

    /** The running request sees the version of its start, but a thread that it starts and a new request see the newest. */
    private void assertVersions(Map<String, Supplier<?>> view, String newest) throws Exception {
        assertEquals("host a1 [b1, c1] 0", description(view));
        assertEquals(newest, elsewhere(() -> description(view)));
        assertEquals(newest, elsewhere(this::describe));
    }

    @Test
    void replacedMethodKeepsTheVersionOfARunningRequest() throws Throwable {
        startApplication();

        application.use(view -> {
            write("plugins/Host.java", HOST.replace("\"host \"", "\"edited \""));
            reloadElsewhere("tier-1");
            assertEquals("edited a1 [b1, c1] 0", description(view));

            write("alpha/Alpha.java", ALPHA.replace("a1", "a2"));
            write("beta/Named.java", PLUGIN.formatted("beta", "b2"));
            reloadElsewhere("tier-2");
            assertEquals("edited a1 [b1, c1] 0", description(view));
            return null;
        });

        assertEquals("edited a2 [b2, c1] 0", describe());
    }

    @Test
    void requestsGetThePreviousVersionWhileACandidateIsCreatedAndAfterItsRejection() throws Throwable {
        write("gate/Gate.java", """
                package gate;
                import java.util.List;
                import java.util.concurrent.Semaphore;
                import java.util.function.Supplier;
                @jolt.api.Service public final class Gate implements Supplier<List<Semaphore>> {
                    public final Semaphore entered = new Semaphore(0);
                    public final Semaphore proceed = new Semaphore(0);
                    public List<Semaphore> get() { return List.of(entered, proceed); }
                }
                """);
        startApplication();
        List<?> gate = (List<?>) application.use(view -> view.get("gate.Gate").get());
        Semaphore entered = (Semaphore) gate.getFirst();
        Semaphore proceed = (Semaphore) gate.getLast();
        write("alpha/Alpha.java", WAITING_ALPHA);
        FutureTask<Void> reload = start(() -> {
            application.reload();
            return null;
        });
        try {
            assertTrue(entered.tryAcquire(LIMIT_SECONDS, TimeUnit.SECONDS), "the constructor did not run");
            assertEquals("host a1 [b1, c1] 0", elsewhere(this::describe));

            application.use(view -> {
                proceed.release();
                result(reload);
                assertEquals("host a1 [b1, c1] 0", description(view));
                return null;
            });
        } finally {
            proceed.release();
        }

        assertRejectedFor("not this version");
        assertEquals("host a1 [b1, c1] 0", describe());
    }

    /** Both implementations and the object in the view have the number of the same configuration. A closed one has none. */
    @Test
    void everyRequestSeesOneVersionDuringManyReloads() throws Throwable {
        int reloads = 200;
        write("ports/Left.java", "package ports; public interface Left { int left(); }");
        write("ports/Right.java", "package ports; public interface Right { int right(); }");
        write("ports/Both.java", """
                package ports;
                import java.util.List;
                import java.util.function.Supplier;
                @jolt.api.Service public final class Both implements Supplier<List<Integer>> {
                    private final Left left;
                    private final Right right;
                    public Both(Left left, Right right) { this.left = left; this.right = right; }
                    public List<Integer> get() { return List.of(left.left(), right.right()); }
                }
                """);
        write("numbers/Number.java", "package numbers; @jolt.api.Config(\"number\") public record Number(int value) {}");
        write("numbers/Lefty.java", """
                package numbers;
                @jolt.api.Service public final class Lefty implements ports.Left, AutoCloseable {
                    private volatile Number number;
                    public Lefty(Number number) { this.number = number; }
                    public int left() { return number.value(); }
                    public void close() { number = null; }
                }
                """);
        write("numbers/Righty.java", """
                package numbers;
                @jolt.api.Service public final class Righty implements ports.Right, java.util.function.Supplier<Integer> {
                    private final Number number;
                    public Righty(Number number) { this.number = number; }
                    public int right() { return number.value(); }
                    public Integer get() { return number.value(); }
                }
                """);
        Files.writeString(settingsFile(), "number.value=0\n");
        // An engine takes the settings when it is created.
        application = newEngine(ConcurrentRequestTest::byClassName);
        application.initialize();
        AtomicInteger finished = new AtomicInteger();
        AtomicBoolean ended = new AtomicBoolean();

        FutureTask<Void> longRequests = requestsUntil(ended, view -> {
            assertOneNumber(view);
            int before = finished.get();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LIMIT_SECONDS);
            while (finished.get() == before && !ended.get()) {
                if (System.nanoTime() > deadline) fail("the request delays the reload");
                Thread.sleep(0, 100_000);
            }
            assertOneNumber(view);
            return null;
        });
        FutureTask<Void> shortRequests = requestsUntil(ended, view -> {
            assertOneNumber(view);
            return null;
        });
        try {
            for (int number = 1; number <= reloads; number++) {
                Files.writeString(settingsFile(), "number.value=" + number + "\n");
                application.reload();
                finished.set(number);
            }
        } finally {
            ended.set(true);
        }

        result(longRequests);
        result(shortRequests);
        assertEquals(reloads, published.size(), log::toString);
        awaitClosings(reloads);
        assertEquals(List.of(reloads, reloads), application.use(view -> view.get("ports.Both").get()));
    }

    /** Sends one request after the other, and at least one. */
    private FutureTask<Void> requestsUntil(AtomicBoolean ended, ReloadEngine.ViewCall<Map<String, Supplier<?>>, Void> request) {
        return start(() -> {
            try {
                do application.use(request); while (!ended.get());
                return null;
            } catch (Exception | Error e) {
                throw e;
            } catch (Throwable e) {
                throw new AssertionError(e);
            }
        });
    }

    private static void assertOneNumber(Map<String, Supplier<?>> view) {
        Object number = view.get("numbers.Righty").get();
        assertEquals(List.of(number, number), view.get("ports.Both").get());
    }

    @Test
    void classloaderOfAnEarlierVersionIsReleasedWhileALaterOneIsInUse() throws Throwable {
        startApplication();
        write("alpha/Alpha.java", CLOSEABLE_ALPHA);
        reloadElsewhere("tier-2");
        WeakReference<ClassLoader> first = loaderOfAlpha();
        write("alpha/Alpha.java", ALPHA.replace("a1", "a2"));
        reloadElsewhere("tier-2");
        awaitClosings(1);

        application.use(view -> {
            write("alpha/Alpha.java", ALPHA.replace("a1", "a3"));
            reloadElsewhere("tier-2");
            awaitRelease(first);
            assertEquals("host a2 [b1, c1] 0", description(view));
            return null;
        });
    }

    @Test
    void classloaderOfALaterVersionIsReleasedWhileAnEarlierOneIsInUse() throws Throwable {
        startApplication();

        application.use(view -> {
            write("alpha/Alpha.java", ALPHA.replace("a1", "a2"));
            reloadElsewhere("tier-2");
            WeakReference<ClassLoader> second = elsewhere(() -> {
                try {
                    return loaderOfAlpha();
                } catch (Throwable e) {
                    throw new AssertionError(e);
                }
            });
            write("alpha/Alpha.java", ALPHA.replace("a1", "a3"));
            reloadElsewhere("tier-2");
            awaitRelease(second);
            assertEquals("host a1 [b1, c1] 0", description(view));
            return null;
        });
    }

    /** A separate method, because its local variables could keep the objects reachable. */
    private WeakReference<ClassLoader> loaderOfAlpha() throws Throwable {
        return application.use(view -> new WeakReference<>(view.get("alpha.Alpha").getClass().getClassLoader()));
    }

    private static void awaitRelease(WeakReference<ClassLoader> loader) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (loader.get() != null) {
            if (System.nanoTime() > deadline) fail("the classloader is still reachable");
            System.gc();
            Thread.sleep(10);
        }
    }
}
