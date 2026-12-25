package jolt.reload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

/** The decisions about replaced classloaders, with collections that the test controls. */
class ReplacedLoadersTest {
    /** Prints whether the collection of this JVM frees classloaders. */
    static final class RealCollection {
        public static void main(String[] arguments) { System.out.print(ClassUnloading.request()); }
    }

    private final List<String> log = new ArrayList<>();
    /** What each collection does, in this order. It returns whether the JVM frees classloaders. */
    private final Queue<BooleanSupplier> collections = new ArrayDeque<>();
    private boolean ended;
    private final ReplacedLoaders loaders = new ReplacedLoaders(
            () -> collections.remove().getAsBoolean(), Duration.ZERO, () -> ended, log::add);

    /** A classloader that stays in memory until the reference is cleared. */
    private WeakReference<ClassLoader> release(String module) {
        WeakReference<ClassLoader> loader = new WeakReference<>(ClassLoader.getSystemClassLoader());
        loaders.release(Map.of(module, loader));
        return loader;
    }

    private List<WeakReference<ClassLoader>> release(String module, int count) {
        List<WeakReference<ClassLoader>> released = new ArrayList<>();
        for (int index = 0; index < count; index++) released.add(release(module));
        return released;
    }

    private static boolean free(List<WeakReference<ClassLoader>> released) {
        released.forEach(WeakReference::clear);
        return true;
    }

    /** Runs the check that must be due, with exactly these collections. */
    private void check(BooleanSupplier... expected) {
        collections.addAll(List.of(expected));
        assertTrue(loaders.isDue());
        loaders.note();
        loaders.check();
        assertTrue(collections.isEmpty(), "fewer collections than expected");
        assertFalse(loaders.isDue());
    }

    private static String line(String modules) {
        return "ERROR replaced versions of modules are still in memory: " + modules + ". Something still refers to them,"
                + " not necessarily in these modules: for example a running thread, or a listener or an entry in a provided"
                + " resource or in a module that was not recreated. End or remove it in close, or do not store it there."
                + " Then restart Jolt to free them";
    }

    @Test
    void checkNeedsThreeNewClassloadersOfOneModuleInMemory() {
        release("pool", 2);
        release("mail");
        assertFalse(loaders.isDue());
        free(release("pool", 1));
        assertFalse(loaders.isDue());

        release("pool");
        check(() -> true, () -> true);

        release("pool", 2);
        assertFalse(loaders.isDue());
        assertEquals(List.of(line("pool (3 versions)")), log);
    }

    @Test
    void fewerThanThreeSurvivorsAreNotReported() {
        List<WeakReference<ClassLoader>> released = release("pool", 3);

        check(() -> free(released.subList(0, 1)));
        List<WeakReference<ClassLoader>> more = release("pool", 3);
        check(() -> free(more) && free(released.subList(0, 2)));

        assertEquals(List.of(), log);
    }

    @Test
    void whatOnlyTheFirstCollectionLeavesIsNotReported() {
        List<WeakReference<ClassLoader>> released = release("pool", 3);

        check(() -> true, () -> free(released));
        assertEquals(List.of(), log);
        release("pool", 3);
        check(() -> true, () -> true);

        assertEquals(List.of(line("pool (3 versions)")), log);
    }

    @Test
    void sameNumberIsNotReportedAgain() {
        release("pool", 3);
        check(() -> true, () -> true);
        List<WeakReference<ClassLoader>> healthy = release("pool", 3);
        check(() -> free(healthy));
        List<WeakReference<ClassLoader>> late = release("pool", 3);
        check(() -> free(late.subList(1, 3)), () -> free(late));

        assertEquals(List.of(line("pool (3 versions)")), log);
    }

    @Test
    void higherNumberIsReportedAgainAlsoAfterALowerOne() {
        List<WeakReference<ClassLoader>> first = release("pool", 3);
        check(() -> true, () -> true);
        release("pool", 3);
        check(() -> true, () -> true);
        List<WeakReference<ClassLoader>> healthy = release("pool", 3);
        check(() -> free(healthy) && free(first));
        release("pool", 3);
        check(() -> true, () -> true);

        assertEquals(List.of(line("pool (3 versions)"), line("pool (6 versions)"), line("pool (6 versions)")), log);
    }

    @Test
    void lineNamesAllModulesWithThreeVersionsInOrder() {
        release("web", 3);
        check(() -> true, () -> true);
        release("mail", 2);
        release("pool", 3);
        check(() -> true, () -> true);

        assertEquals(List.of(line("web (3 versions)"), line("pool (3 versions), web (3 versions)")), log);
    }

    @Test
    void collectionThatFreesNoClassloadersGivesNoResult() {
        release("pool", 3);
        check(() -> true, () -> true);
        List<WeakReference<ClassLoader>> second = release("pool", 3);
        check(() -> false);
        List<WeakReference<ClassLoader>> third = release("pool", 3);
        check(() -> true, () -> false);
        assertEquals(List.of(line("pool (3 versions)")), log);

        // Four remain: more than the three of the last result, fewer than the failed checks have seen.
        List<WeakReference<ClassLoader>> last = release("pool", 3);
        check(() -> free(second) && free(third.subList(0, 2)) && free(last), () -> true);

        assertEquals(List.of(line("pool (3 versions)"), line("pool (4 versions)")), log);
    }

    @Test
    void endStopsTheCheckBeforeItsNextCollectionOrLine() {
        release("pool", 3);
        check(() -> ended = true);
        ended = false;
        release("pool", 3);
        check(() -> true, () -> ended = true);

        assertEquals(List.of(), log);
    }

    @Test
    void collectionOfAJvmThatKeepsClassesDoesNotCount() throws Exception {
        ProcessBuilder builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xnoclassgc", "-cp", System.getProperty("java.class.path"), RealCollection.class.getName()).redirectErrorStream(true);
        builder.environment().keySet().removeAll(List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"));
        Process process = builder.start();
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS));
            assertEquals("false", new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        } finally {
            process.destroyForcibly();
        }
    }
}
