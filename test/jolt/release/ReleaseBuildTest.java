package jolt.release;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import jolt.library.Libraries;
import jolt.library.LibraryBuilder;
import jolt.library.LibraryBuilder.Library;
import jolt.library.LibraryRepository;
import jolt.source.ModuleFiles;
import jolt.source.SourceFile;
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

        assertEquals(List.of("compile error [web] " + ModuleFiles.source(root, "web/Page.java") + ":2: error: "
                        + "no bean implements java.lang.Runnable required by web.Page; declare a @Provides method with exactly this result"
                        + " type\n"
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
        assertTrue(errors.getFirst().contains("no bean of type int required by web.Pool; a setting belongs in a record with"
                + " @Config\n"), errors::toString);
        assertTrue(errors.getLast().contains("no bean of type [Ljava.lang.String; required by web.Pool\n"), errors::toString);
    }

    @Test
    void failedBuildWithLibrariesWritesNothing() throws Exception {
        Library library = library("package state.inner; public class A {}", "state/inner/A.java");
        write("libraries.txt", library.line());
        write("state/Store.java", "package state; class Store extends state.inner.Missing {}");
        assertTrue(errorsOf(target.toString()).getFirst().contains("cannot find symbol"));
        assertTargetIsUnchanged();

        write("state/Store.java", STORE);
        Path obstacle = Files.createFile(target.resolveSibling("app-libraries"));
        assertThrows(IOException.class, () -> build(target.toString()));
        Files.delete(obstacle);
        assertTargetIsUnchanged();

        write("state/inner/B.java", "package state.inner; class B {}");

        assertEquals(List.of("compile error [state] " + ModuleFiles.source(root, "state/inner/B.java")
                + ": package state.inner is in a library"), errorsOf(target.toString()));
        assertTargetIsUnchanged();
    }

    /** Both versions have the same name, so only the checksum distinguishes their copies. */
    @Test
    void copiesOfLibrariesStayUnlessTheyAreDamaged() throws Exception {
        write("state/Store.java", STORE);
        Library first = library("package base; public class A {}", "base/A.java");
        write("libraries.txt", first.line());
        build(target.toString());
        byte[] release = Files.readAllBytes(target);
        Path copies = target.resolveSibling("app-libraries");
        Path firstCopy = copies.resolve("base-1.0-" + first.checksum().substring(0, 12) + ".jar");
        FileTime time = FileTime.fromMillis(1_000_000_000_000L);
        Files.setLastModifiedTime(firstCopy, time);

        build(target.toString());
        assertEquals(time, Files.getLastModifiedTime(firstCopy));

        byte[] content = Files.readAllBytes(firstCopy);
        Files.writeString(firstCopy, "damaged");
        build(target.toString());
        assertArrayEquals(content, Files.readAllBytes(firstCopy));
        assertArrayEquals(release, Files.readAllBytes(target));

        Library second = library("package base; public class A { int added; }", "base/A.java");
        write("libraries.txt", second.line());
        build(target.toString());
        assertEquals(List.of(first, second).stream().map(library -> "base-1.0-" + library.checksum().substring(0, 12) + ".jar")
                .sorted().toList(), filesIn(copies));
        assertEquals(List.of("app-libraries", "app-source", "app.jar"), filesIn(target.getParent()));
    }

    private Library library(String text, String file) throws IOException {
        return new LibraryBuilder(directory, "base").source(file, text).install(directory.resolve("libraries"));
    }

    @Test
    void rootWithoutModulesIsAnError() throws Exception {
        Files.createDirectory(root.resolve("empty"));

        assertEquals(List.of("no modules in " + root + " — each directory with Java files in src/main/java is a module"),
                errorsOf(target.toString()));
        assertTargetIsUnchanged();
    }

    @Test
    void invalidTextIsReportedBeforeFilesOutsideOfModules() throws Exception {
        write("Main.java", "");
        Path tool = Files.createDirectories(root.resolve("tools/scripts")).resolve("Tool.java");
        Files.writeString(tool, "");
        write("state/Store.java", "");
        Files.write(ModuleFiles.source(root, "state/Store.java"), new byte[] {(byte) 0xff});

        assertEquals(List.of("not valid UTF-8: " + ModuleFiles.source(root, "state/Store.java")), errorsOf(target.toString()));

        Files.writeString(ModuleFiles.source(root, "state/Store.java"), STORE);
        assertEquals(List.of("Java files outside of a module: [Main.java, tools/scripts/Tool.java]"
                + " — the sources of a module are in <module>/src/main/java"),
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

    /** The path also leads through a link, and through a directory that does not exist. */
    @Test
    void targetCanBeInAModule() throws Exception {
        write("state/Store.java", STORE);
        Files.createSymbolicLink(directory.resolve("link"), root);

        build(directory.resolve("missing/../link/state/app.jar").toString());
        build(target.toString());

        assertEquals(-1, Files.mismatch(target, root.resolve("state/app.jar")));
        assertEquals(List.of("app.jar", "src"), filesIn(root.resolve("state")));
        assertEquals(List.of("did not write the generated source to " + root.resolve("state/app-source")
                + ", because the source root of the application is there"), notes);
        assertFalse(Files.exists(directory.resolve("missing")));
    }

    @Test
    void generatedSourceIsNotWrittenIntoTheRootThroughALink() throws Exception {
        write("state/Store.java", STORE);
        Files.createSymbolicLink(target.resolveSibling("app-source"), root);

        build(target.toString());

        assertEquals(List.of("state"), filesIn(root));
    }

    @Test
    void fileInPlaceOfTheGeneratedSourceStays() throws Exception {
        write("state/Store.java", STORE);
        Path file = Files.writeString(target.resolveSibling("app-source"), "own").toRealPath();

        build(target.toString());

        assertEquals("own", Files.readString(file));
        assertTrue(Files.size(target) > 1_000);
        assertEquals(1, notes.size(), notes::toString);
        assertTrue(notes.getFirst().startsWith("did not write all of the generated source to " + file + ": "), notes::toString);
    }

    @Test
    void sourceIsNotReplacedByTheTarget() throws Exception {
        write("state/Store.java", STORE);
        String source = ModuleFiles.source(root, "state/Store.java").toString();

        assertEquals(List.of("the target has the name of a Java source: " + source), errorsOf(source));
        assertEquals(STORE, Files.readString(ModuleFiles.source(root, "state/Store.java")));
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
        assertEquals(List.of("app.jar", "link-source", "link.jar"), filesIn(target.getParent()));
    }

    /** Everything else that is in the directory belongs to someone else. */
    @Test
    void generatedSourceBesideTheTargetIsThatOfTheLastBuild() throws Exception {
        write("state/Store.java", STORE);
        write("web/Page.java", "package web;\n@jolt.api.Service public class Page { public Page(state.Store store) {} }\n");
        build(target.toString());
        Path source = target.resolveSibling("app-source");
        assertTrue(Files.readString(source.resolve("web/JoltModuleBootstrap.java")).contains("return new Page((Store) dependency0);"));
        Files.writeString(source.resolve("web/notes.txt"), "kept");
        Files.writeString(source.resolve("jolt/application/Module0.java"), "earlier");
        Files.delete(ModuleFiles.source(root, "web/Page.java"));

        build(target.toString());

        assertEquals(List.of("notes.txt"), filesIn(source.resolve("web")));
        assertEquals(List.of("JoltModuleBootstrap.java"), filesIn(source.resolve("state")));
        assertEquals(List.of("Main.java"), filesIn(source.resolve("jolt/application")));
        assertTrue(Files.readString(source.resolve("jolt/application/Main.java")).contains("state.JoltModuleBootstrap.create0("));
    }

    @Test
    void targetAmongTheResourceFilesIsAnError() throws Exception {
        write("state/Store.java", STORE);
        Path place = root.resolve("state/src/main/resources/app.jar");

        assertEquals(List.of("the target would be a resource file of the application: " + place), errorsOf(place.toString()));
        assertFalse(Files.exists(place.getParent()));
    }

    @Test
    void linksThatAreNotModulesAreNamed() throws Exception {
        write("state/Store.java", STORE);
        Files.createSymbolicLink(root.resolve("linked"), root.resolve("state"));
        Files.createSymbolicLink(ModuleFiles.source(root, "state/again"), root.resolve("state"));

        build(target.toString());

        assertEquals(List.of("ignored links to directories: [linked, state/src/main/java/state/again]"
                + " — a module, its sources and its resource files must be in directories themselves"), notes);
    }

    private void write(String path, String text) throws IOException {
        ModuleFiles.write(root, path, text);
    }

    private void build(String targetFile) throws Exception {
        var repository = new LibraryRepository(
                URI.create("http://127.0.0.1:1/"), Duration.ofSeconds(10), Duration.ofSeconds(10), notes::add);
        new ReleaseBuild(framework(), file -> Libraries.of(file, directory.resolve("libraries"), repository), notes::add)
                .build(directory.resolve("source").toString(), targetFile);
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
