package jolt.release;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ReleaseBuildTest {
    private static final String STORE = "package state;\n@jolt.api.Service public class Store {}\n";

    @TempDir
    private Path directory;
    private Path root;
    private Path target;
    private final List<String> notes = new ArrayList<>();

    @BeforeEach
    void createRootAndPreviousTarget() throws IOException {
        root = Files.createDirectory(directory.resolve("source")).toRealPath();
        target = Files.createDirectory(directory.resolve("target")).resolve("app.jar");
        Files.writeString(target, "previous");
    }

    @Test
    void wiringErrorsKeepThePreviousTarget() throws Exception {
        write("web/Page.java", "package web;\n@jolt.api.Service public class Page { public Page(Runnable task) {} }\n");

        assertEquals(List.of("compile error [web] " + root.resolve("web/Page.java") + ":2: error: "
                        + "no bean implements java.lang.Runnable required by web.Page\n"
                        + "@jolt.api.Service public class Page { public Page(Runnable task) {} }\n"
                        + " ".repeat(50) + "^"),
                errorsOf(target.toString()));
        assertTargetIsUnchanged();
    }

    @Test
    void parametersThatNoObjectCanHaveAreWiringErrors() throws Exception {
        write("web/Pool.java", "package web;\n@jolt.api.Service public class Pool { public Pool(int size, String[] names) {} }\n");

        List<String> errors = errorsOf(target.toString());

        assertEquals(2, errors.size(), errors::toString);
        assertTrue(errors.getFirst().contains("no bean of type int required by web.Pool"), errors::toString);
        assertTrue(errors.getLast().contains("no bean of type [Ljava.lang.String; required by web.Pool"), errors::toString);
    }

    @Test
    void rootWithoutModulesIsAnError() throws Exception {
        Files.createDirectory(root.resolve("empty"));

        assertEquals(List.of("no modules in " + root + " — each directory with Java files is a module"),
                errorsOf(target.toString()));
        assertTargetIsUnchanged();
    }

    @Test
    void invalidTextIsReportedBeforeFilesOutsideOfModules() throws Exception {
        write("Main.java", "");
        Files.createDirectory(root.resolve("state"));
        Files.write(root.resolve("state/Store.java"), new byte[] {(byte) 0xff});

        assertEquals(List.of("not valid UTF-8: " + root.resolve("state/Store.java")), errorsOf(target.toString()));

        Files.writeString(root.resolve("state/Store.java"), STORE);
        assertEquals(List.of("Java files outside of a module: [Main.java] — each module is a directory in the source root"),
                errorsOf(target.toString()));
        assertTargetIsUnchanged();
    }

    @Test
    void sourceErrorsAreReportedBeforeAPackageConflictAndACycle() throws Exception {
        write("one/A.java", "package one;\nimport two.B;\nclass A {}");
        write("two/B.java", "package two;\nimport one.A;\nclass B {}");
        write("three/C.java", "class C {}");
        write("four/D.java", "package java.lang;\nclass D {}");

        List<String> errors = errorsOf(target.toString());
        assertEquals(2, errors.size(), errors::toString);
        assertTrue(errors.getFirst().startsWith("compile error [four] "), errors::toString);
        assertTrue(errors.getLast().startsWith("compile error [three] "), errors::toString);

        write("three/C.java", "package three;\nclass C {}");
        write("four/D.java", "package one;\nclass D {}");
        errors = errorsOf(target.toString());
        assertEquals(1, errors.size(), errors::toString);
        assertTrue(errors.getFirst().contains("package one"), errors::toString);

        write("four/D.java", "package four;\nclass D {}");
        errors = errorsOf(target.toString());
        assertEquals(1, errors.size(), errors::toString);
        assertTrue(errors.getFirst().contains("cycle"), errors::toString);
        assertTargetIsUnchanged();
    }

    /** Also through a link, in a directory that does not exist, and in one reached from such a directory. */
    @ParameterizedTest
    @ValueSource(strings = {"source/app.jar", "link/app.jar", "source/new/directory/app.jar",
            "missing/../source/app.jar", "missing/../link/app.jar"})
    void targetInTheSourceRootIsAnError(String path) throws Exception {
        write("state/Store.java", STORE);
        Files.createSymbolicLink(directory.resolve("link"), root);

        assertEquals(List.of("the target must not be in the source root: " + directory.resolve(path)),
                errorsOf(directory.resolve(path).toString()));
        assertEquals(List.of("state"), filesIn(root));
    }

    /** On macOS, this directory shows the volume that also has the directories of users and temporary files. */
    @Test
    void targetInTheSourceRootThroughAnotherVolumePathIsAnError() throws Exception {
        write("state/Store.java", STORE);
        Path sameRoot = Path.of("/System/Volumes/Data" + root);
        assumeTrue(Files.isDirectory(sameRoot));

        assertEquals(List.of("the target must not be in the source root: " + sameRoot.resolve("app.jar")),
                errorsOf(sameRoot.resolve("app.jar").toString()));
        assertEquals(List.of("state"), filesIn(root));
    }

    @ParameterizedTest
    @ValueSource(strings = {"target", "missing/../target", "missing/.."})
    void targetThatIsADirectoryIsAnError(String path) throws Exception {
        write("state/Store.java", STORE);

        assertEquals(List.of("the target is a directory: " + directory.resolve(path)),
                errorsOf(directory.resolve(path).toString()));
        assertTargetIsUnchanged();
        assertEquals(List.of("source", "target"), filesIn(directory));
    }

    @Test
    void missingRootIsAnError() throws Exception {
        Files.delete(root);

        assertEquals(List.of("source root not found: " + directory.resolve("source")), errorsOf(target.toString()));
        assertTargetIsUnchanged();
    }

    @Test
    void linkedTargetIsReplacedItself() throws Exception {
        write("state/Store.java", STORE);
        Path link = Files.createSymbolicLink(target.resolveSibling("link.jar"), target);

        build(link.toString());

        assertFalse(Files.isSymbolicLink(link));
        assertTrue(Files.size(link) > 1_000);
        assertEquals("previous", Files.readString(target));
        assertEquals(List.of("app.jar", "link.jar"), filesIn(target.getParent()));
    }

    @Test
    void linksThatAreNotModulesAreNamed() throws Exception {
        write("state/Store.java", STORE);
        Files.createSymbolicLink(root.resolve("linked"), root.resolve("state"));

        build(target.toString());

        assertEquals(List.of("ignored links to directories: [linked] — a module must be a directory itself"), notes);
    }

    private void write(String path, String text) throws IOException {
        Path file = root.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }

    private void build(String targetFile) throws Exception {
        new ReleaseBuild(framework(), notes::add).build(directory.resolve("source").toString(), targetFile);
    }

    private List<String> errorsOf(String targetFile) {
        return assertThrows(BuildException.class, () -> build(targetFile)).errors();
    }

    private void assertTargetIsUnchanged() throws IOException {
        assertEquals("previous", Files.readString(target));
        assertEquals(List.of("app.jar"), filesIn(target.getParent()));
    }

    private static Path framework() throws URISyntaxException {
        return Path.of(ReleaseBuild.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    private static List<String> filesIn(Path directory) throws IOException {
        try (var files = Files.list(directory)) {
            return files.map(file -> file.getFileName().toString()).sorted().toList();
        }
    }
}
