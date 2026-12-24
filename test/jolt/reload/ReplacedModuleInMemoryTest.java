package jolt.reload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Reports of modules whose replaced versions stay in memory, with the collections of the JVM. */
class ReplacedModuleInMemoryTest extends EngineTest {
    private static final String PREFIX = "ERROR replaced versions of modules are still in memory: ";

    /** Keeps every version of the service in memory. */
    private static final String POOL = """
            package pool;
            @jolt.api.Service public final class Pool %s {
                private final int version = 0;
                public Pool() { registry.Registry.OBJECTS.add(this); }
                public void close() {}
            }
            """;

    private static final String WEB = "package web; @jolt.api.Service public final class Page { private final int version = 0; }";

    @BeforeEach
    void writeRegistry() throws Exception {
        write("registry/Registry.java", """
                package registry;
                public final class Registry {
                    public static final java.util.Queue<Object> OBJECTS = new java.util.concurrent.ConcurrentLinkedQueue<>();
                }
                """);
    }

    private void writeVersion(String file, String text, int version) throws Exception {
        write(file, text.replace("version = 0", "version = " + version));
    }

    private void reload() throws Exception { reloadElsewhere(engine, "tier-2"); }

    /** The modules with their numbers, from all lines so far. */
    private List<String> reports() {
        return log.stream().filter(line -> line.startsWith(PREFIX))
                .map(line -> line.substring(PREFIX.length(), line.indexOf(". "))).toList();
    }

    private void awaitReports(String... expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LIMIT_SECONDS);
        while (reports().size() < expected.length) {
            assertTrue(System.nanoTime() < deadline, log::toString);
            Thread.sleep(5);
        }
        assertEquals(List.of(expected), reports());
    }

    @Test
    void modulesInMemoryAreReportedWithoutThoseThatAreFreed() throws Throwable {
        String pool = POOL.formatted("implements AutoCloseable");
        write("pool/Pool.java", pool);
        write("web/Page.java", WEB);
        engine.initialize();

        for (int version = 1; version <= 3; version++) {
            writeVersion("pool/Pool.java", pool, version);
            writeVersion("web/Page.java", WEB, version);
            reload();
        }
        awaitReports("pool (3 versions)");
        for (int version = 4; version <= 5; version++) {
            writeVersion("pool/Pool.java", pool, version);
            reload();
        }
        delete("pool/Pool.java");
        reload();

        awaitReports("pool (3 versions)", "pool (6 versions)");
    }

    @Test
    void modulesWithoutObjectsToCloseAreReportedWithAndWithoutARunningRequest() throws Throwable {
        String pool = POOL.formatted("");
        write("pool/Pool.java", pool);
        engine.initialize();

        engine.use(_ -> {
            for (int version = 1; version <= 4; version++) {
                writeVersion("pool/Pool.java", pool, version);
                reload();
            }
            return null;
        });
        awaitReports("pool (4 versions)");
        for (int version = 5; version <= 7; version++) {
            writeVersion("pool/Pool.java", pool, version);
            reload();
        }

        awaitReports("pool (4 versions)", "pool (7 versions)");
    }
}
