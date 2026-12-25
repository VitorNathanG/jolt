package jolt.reload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.function.Supplier;
import jolt.source.ChangedFileException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The module web uses base, and other is independent. The object of each module counts its calls, so a new one starts at 1, and reads
 * the files base/text.txt, web/text.txt and other/text.txt.
 */
class ResourceReloadTest extends EngineTest {
    private static final String READER = """
            package %1$s;
            @jolt.api.Service public class Reader implements java.util.function.Supplier<String> {
                private int calls;
                %2$s
                public String get() {
                    return "%1$s " + ++calls + " " + text("base/text.txt") + " " + text("web/text.txt") + " " + text("other/text.txt");
                }
                static String text(String name) {
                    try (var content = Reader.class.getClassLoader().getResourceAsStream(name)) {
                        return content == null ? "-" : new String(content.readAllBytes());
                    } catch (java.io.IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                }
            }
            """;

    private ReloadEngine<Map<String, Supplier<?>>> application;

    @BeforeEach
    void writeModules() throws Exception {
        write("base/Reader.java", READER.formatted("base", ""));
        write("web/Reader.java", READER.formatted("web", "base.Reader used;"));
        write("other/Reader.java", READER.formatted("other", ""));
        writeResource("base", "base/text.txt", "b1");
        writeResource("web", "web/text.txt", "w1");
        application = newEngine(EngineTest::byClassName);
    }

    private void start() throws Throwable {
        application.initialize();
        assertEquals("base 1 b1 - -, web 1 b1 w1 -, other 1 - - -", texts());
    }

    private String texts() throws Throwable { return call("base.Reader") + ", " + call("web.Reader") + ", " + call("other.Reader"); }

    private Object call(String type) throws Throwable { return application.use(objects -> objects.get(type).get()); }

    private List<Path> classFiles() throws IOException {
        return outputFiles().stream().filter(file -> file.toString().endsWith(".class")).toList();
    }

    private void reload(String outcome) throws IOException {
        log.clear();
        application.reload();
        assertTrue(log.getLast().startsWith("profile: " + outcome + " "), log::toString);
    }

    @Test
    void lookupsFindExactNamesOfFilesInTheModuleAndItsDependencies() throws Throwable {
        writeResource("web", "web/a b%20#1.txt", "special");
        write("web/Names.java", """
                package web;
                import java.util.*;
                @jolt.api.Service public class Names implements java.util.function.Supplier<List<Object>> {
                    public List<Object> get() {
                        try {
                            ClassLoader loader = Names.class.getClassLoader();
                            return List.of(
                                    new String(Names.class.getResourceAsStream("a b%20#1.txt").readAllBytes()),
                                    new String(Names.class.getResource("/web/a b%20#1.txt").openStream().readAllBytes()),
                                    Collections.list(loader.getResources("base/text.txt")).size(),
                                    new String(new java.net.URL(loader.getResource("web/a b%20#1.txt"), "text.txt").openStream().readAllBytes()),
                                    loader.getResource("base/TEXT.txt") == null, loader.getResource("web") == null, loader.getResource("web/") == null,
                                    loader.getResource("web/../web/text.txt") == null, loader.getResource("web/Names.java") == null,
                                    loader.getResource("java/lang/Object.class") != null);
                        } catch (java.io.IOException e) {
                            throw new java.io.UncheckedIOException(e);
                        }
                    }
                }
                """);
        start();

        assertEquals(List.of("special", "special", 1, "w1", true, true, true, true, true, true), call("web.Names"));
    }

    /** The module direct receives an object of base through an interface of another module. The module top uses base only through web. */
    @Test
    void changedAddedAndDeletedFilesRecreateTheirModuleAndItsUsers() throws Throwable {
        write("port/Port.java", "package port; public interface Port {}");
        write("base/Adapter.java", "package base; @jolt.api.Service public class Adapter implements port.Port {}");
        write("direct/Reader.java", READER.formatted("direct", "public Reader(@jolt.api.Direct port.Port port) {}"));
        write("top/Reader.java", READER.formatted("top", "web.Reader used;"));
        start();
        assertEquals("direct 1 - - -", call("direct.Reader"));
        assertEquals("top 1 b1 w1 -", call("top.Reader"));
        List<Path> classes = classFiles();

        writeResource("base", "base/text.txt", "b2");
        reload("tier-2");
        assertEquals("base 1 b2 - -, web 1 b2 w1 -, other 2 - - -", texts());
        assertEquals("direct 1 - - -", call("direct.Reader"));
        assertEquals("top 1 b2 w1 -", call("top.Reader"));
        assertEquals(classes, classFiles());
        assertTrue(log.contains("recreated for direct parameters: [direct]"), log::toString);
        assertTrue(log.contains("change detected: [base/src/main/resources/base/text.txt]"), log::toString);
        assertTrue(log.contains("recreated for changed resource files: [base]"), log::toString);
        assertTrue(log.stream().anyMatch(line -> line.startsWith("tier 2: changes in [] — dropped=[")), log::toString);

        Files.delete(resource("web", "web/text.txt"));
        writeResource("other", "other/text.txt", "o1");
        reload("tier-2");
        assertEquals("base 2 b2 - -, web 1 b2 - -, other 1 - - o1", texts());
        assertTrue(log.contains("recreated for changed resource files: [other, web]"), log::toString);

        writeResource("other", "other/text.txt", "o1");
        reload("no-change");
    }

    @Test
    void editOfAMethodAndAChangedFileAreAppliedTogether() throws Throwable {
        start();
        write("other/Reader.java", READER.formatted("other", "").replace("\"other \"", "\"edited \""));
        writeResource("web", "web/text.txt", "w2");

        reload("tier-2");

        assertEquals("base 2 b1 - -, web 1 b1 w2 -, edited 1 - - -", texts());
    }

    @Test
    void newModuleArrivesWithItsFiles() throws Throwable {
        start();
        write("added/Reader.java", READER.formatted("added", "base.Reader used;"));
        writeResource("added", "other/text.txt", "a1");

        reload("tier-2");

        assertEquals("added 1 b1 - a1", call("added.Reader"));
        assertEquals("base 2 b1 - -, web 2 b1 w1 -, other 2 - - -", texts());
    }

    /** Directories without a changed file are links to those of an earlier version. */
    @Test
    void unchangedFilesStayAvailableBesideChangedOnes() throws Throwable {
        for (String name : List.of("top.txt", "web/more.txt", "web/deep/below/one.txt", "web/deep/two.txt", "web/other/three.txt"))
            writeResource("web", name, "same");
        write("web/Same.java", """
                package web;
                @jolt.api.Service public class Same implements java.util.function.Supplier<String> {
                    public String get() {
                        String all = "";
                        for (String name : "top.txt web/more.txt web/deep/below/one.txt web/deep/two.txt web/other/three.txt".split(" "))
                            all += Reader.text(name) + " ";
                        return all + Reader.text("web/text.txt");
                    }
                }
                """);
        start();
        for (String version : List.of("w2", "w3")) {
            writeResource("web", "web/text.txt", version);
            reload("tier-2");
            assertEquals("same same same same same " + version, call("web.Same"));
        }
        writeResource("web", "web/deep/two.txt", "new");
        Files.delete(resource("web", "web/deep/below/one.txt"));
        reload("tier-2");
        assertEquals("same same - new same w3", call("web.Same"));
        Files.delete(resource("web", "web/deep/two.txt"));
        writeResource("web", "web/deep/two.txt/part.txt", "in a directory");
        reload("tier-2");
        assertEquals("same same - - same w3", call("web.Same"));
        Files.delete(resource("web", "web/deep/two.txt/part.txt"));
        Files.delete(resource("web", "web/deep/two.txt"));
        writeResource("web", "web/deep/two.txt", "same");
        writeResource("web", "web/deep/below/one.txt", "same");
        reload("tier-2");
        assertEquals("same same same same same w3", call("web.Same"));
    }

    @Test
    void runningCallKeepsTheFilesOfItsVersion() throws Throwable {
        writeResource("web", "other/text.txt", "m1");
        application.initialize();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        FutureTask<Object> call = start(() -> {
            try {
                return application.use(objects -> {
                    entered.countDown();
                    finish.await();
                    return objects.get("web.Reader").get();
                });
            } catch (Throwable e) {
                throw new AssertionError(e);
            }
        });
        entered.await();
        writeResource("base", "base/text.txt", "b2");
        writeResource("web", "web/text.txt", "w2");
        reload("tier-2");
        writeResource("web", "other/text.txt", "m2");
        reload("tier-2");
        finish.countDown();

        assertEquals("web 1 b1 w1 m1", result(call));
        assertEquals("web 1 b2 w2 m2", call("web.Reader"));
    }

    @Test
    void moduleThatDoesNotCompileKeepsItsFiles() throws Throwable {
        write("base/Settings.java", "package base; @jolt.api.Config(\"base\") public record Settings(@jolt.api.Default(\"1\") int size) {}");
        start();
        write("base/Reader.java", "package base; class Reader { wrong }");
        writeResource("base", "base/text.txt", "b2");
        writeResource("web", "web/text.txt", "w2");

        reload("tier-2");
        assertEquals("base 2 b1 - -, web 1 b1 w2 -, other 2 - - -", texts());

        write("other/Reader.java", READER.formatted("other", "").replace("\"other \"", "\"edited \""));
        reload("tier-1");
        assertEquals("base 3 b1 - -, web 2 b1 w2 -, edited 3 - - -", texts());

        Files.writeString(settingsFile(), "base.size=2");
        reload("tier-2");
        assertEquals("base 1 b1 - -, web 1 b1 w2 -, edited 4 - - -", texts());

        write("base/Reader.java", READER.formatted("base", ""));
        reload("tier-2");
        assertEquals("base 1 b2 - -, web 1 b2 w2 -, edited 5 - - -", texts());
    }

    @Test
    void fileThatMovesOutOfAModuleThatDoesNotCompileIsAConflict() throws Throwable {
        start();
        write("base/Reader.java", "package base; class Reader { wrong }");
        Path before = resource("base", "base/text.txt");
        Path after = resource("other", "base/text.txt");
        Files.createDirectories(after.getParent());
        Files.move(before, after);

        reload("conflict-rejected");

        assertTrue(log.stream().anyMatch(line -> line.contains("resource file base/text.txt is in more than one module: ")
                && line.contains(before.toString()) && line.contains(after.toString())), log::toString);
        assertEquals("base 2 b1 - -, web 2 b1 w1 -, other 2 - - -", texts());
    }

    @Test
    void fileThatChangesDuringAReloadFailsIt() throws Throwable {
        start();
        List<Path> outputs = outputFiles();
        writeResource("web", "web/text.txt", "w2");
        onLog = line -> {
            if (!line.startsWith("change detected: ")) return;
            onLog = _ -> {};
            try {
                writeResource("web", "web/text.txt", "w3");
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        };
        log.clear();

        ChangedFileException failure = assertThrows(ChangedFileException.class, application::reload);

        assertEquals(resource("web", "web/text.txt") + " changed after it was read", failure.getMessage());
        assertEquals("base 2 b1 - -, web 2 b1 w1 -, other 2 - - -", texts());
        assertEquals(outputs, outputFiles());
        reload("tier-2");
        assertEquals("base 3 b1 - -, web 1 b1 w3 -, other 3 - - -", texts());
    }

    @Test
    void rejectedCandidateLeavesNoCopies() throws Throwable {
        write("other/Reader.java", READER.formatted("other", "{ if (text(\"other/text.txt\").equals(\"bad\")) throw new IllegalStateException(\"bad text\"); }"));
        writeResource("other", "other/unchanged/linked.txt", "same");
        start();
        List<Path> outputs = outputFiles();
        writeResource("other", "other/text.txt", "bad");

        reload("reload-error");

        assertRejectedFor("bad text");
        assertEquals("base 2 b1 - -, web 2 b1 w1 -, other 2 - - -", texts());
        assertEquals(outputs, outputFiles());
    }

    @Test
    void keptObjectStaysOpenWhenAFileOfItsModuleChanges() throws Throwable {
        write("base/Pool.java", """
                package base;
                public class Pool {
                    @jolt.api.Provides public static java.util.concurrent.ConcurrentLinkedQueue<String> queue() {
                        return new java.util.concurrent.ConcurrentLinkedQueue<>(java.util.List.of(Reader.text("base/text.txt")));
                    }
                }
                """);
        write("web/Page.java", """
                package web;
                import java.util.concurrent.ConcurrentLinkedQueue;
                @jolt.api.Service public class Page implements java.util.function.Supplier<Object> {
                    private final ConcurrentLinkedQueue<String> queue;
                    public Page(ConcurrentLinkedQueue<String> queue) { this.queue = queue; }
                    public Object get() { return queue; }
                }
                """);
        start();
        Object queue = call("web.Page");

        writeResource("base", "base/text.txt", "b2");
        reload("tier-2");

        assertSame(queue, call("web.Page"));
        assertEquals("[b1]", queue.toString());
        assertFalse(log.stream().anyMatch(line -> line.startsWith("recreated for replaced provided resources")), log::toString);
    }
}
