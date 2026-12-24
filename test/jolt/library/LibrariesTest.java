package jolt.library;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import jolt.library.LibraryBuilder.Library;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Reads the libraries of an application from real files. */
class LibrariesTest {
    private static final String CHECKSUM = "0123456789abcdef".repeat(4);

    @TempDir
    private Path directory;
    private Path root;
    private Path stored;

    @BeforeEach
    void createDirectories() throws IOException {
        root = Files.createDirectory(directory.resolve("source"));
        stored = directory.resolve("libraries");
    }

    @Test
    void missingFileMeansNoLibraries() throws Exception {
        Libraries libraries = read();

        assertEquals(List.of(), libraries.jars());
        assertEquals(Set.of(), libraries.packages());
        assertEquals("", libraries.text());
    }

    @Test
    void librariesKeepTheOrderOfTheirLines() throws Exception {
        Library second = library("alpha").source("alpha/inner/A.java", "package alpha.inner; public class A {}")
                .install(stored);
        Library first = library("beta").source("beta/B.java", "package beta; public class B {}").install(stored);
        String text = "# Comment\r\n\n  \t" + first.line() + "  \n  # " + second.line() + "\n" + second.name() + "\t sha256:"
                + second.checksum().toUpperCase(Locale.ROOT);
        list(text);

        Libraries libraries = read();

        assertEquals(List.of(new Libraries.Library(first.jar(), first.checksum()),
                new Libraries.Library(second.jar(), second.checksum())), libraries.all());
        assertEquals(Set.of("beta", "alpha.inner"), libraries.packages());
        assertEquals(text, libraries.text());
    }

    @ParameterizedTest
    @ValueSource(strings = {"base", "com.acme:base", "com.acme:base:1.0:sources", ":base:1.0", "com.acme:base:",
            "com.acme:..:1.0", "com.acme:base:..", "com.acme:base:1/0", "com.acme:básico:1.0", "com.acme:base:1.0 0123", "com.acme:base:1.0 sha256:0123",
            "com.acme:base:1.0 sha1:" + "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            "com.acme:base:1.0 sha256:" + "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef" + " # text"})
    void lineWithAnotherFormIsAnError(String line) throws Exception {
        list("# Comment\n" + line);

        assertEquals(List.of("libraries.txt:2: expected group:artifact:version sha256:<64 hexadecimal digits>, found: " + line),
                errors());
    }

    /** The second line names a missing file, which is not looked for. */
    @Test
    void errorsInTheFormOfAllLinesAreReportedTogether() throws Exception {
        list("wrong\ncom.acme:base:1.0 sha256:" + CHECKSUM + "\ncom.acme:base:2.0 sha256:" + CHECKSUM);

        assertEquals(List.of(
                "libraries.txt:1: expected group:artifact:version sha256:<64 hexadecimal digits>, found: wrong",
                "libraries.txt:3: com.acme:base is already in line 2"), errors());
    }

    @Test
    void fileThatIsNotTextIsAnError() throws Exception {
        Files.write(root.resolve("libraries.txt"), "# é".getBytes(StandardCharsets.ISO_8859_1));

        assertEquals(List.of("not valid UTF-8: " + root.resolve("libraries.txt")), errors());
    }

    @Test
    void directoryInsteadOfTheFileIsAnError() throws Exception {
        Files.createDirectory(root.resolve("libraries.txt"));

        assertTrue(errors().getFirst().startsWith("cannot read " + root.resolve("libraries.txt")), errors()::toString);
    }

    @Test
    void librariesThatCannotBeUsedAreReportedTogether() throws Exception {
        Library unpinned = library("unpinned").source("unpinned/A.java", "package unpinned; class A {}").install(stored);
        Library changed = library("changed").source("changed/A.java", "package changed; class A {}").install(stored);
        Library broken = library("broken").install(stored);
        Files.writeString(broken.jar(), "<html>");
        list("com.acme:missing:1.0\n" + unpinned.name() + "\n" + changed.name() + " sha256:" + CHECKSUM + "\n" + broken.name());

        List<String> errors = errors();

        assertEquals(4, errors.size(), errors::toString);
        assertTrue(errors.get(0).startsWith("libraries.txt:1: cannot download com.acme:missing:1.0 from"
                + " http://127.0.0.1:1/com/acme/missing/1.0/missing-1.0.jar: java.net.ConnectException"), errors::toString);
        assertTrue(errors.get(0).endsWith("; place its JAR at " + stored.resolve("com.acme/missing/1.0/missing-1.0.jar")),
                errors::toString);
        assertEquals("libraries.txt:2: com.acme:unpinned:1.0 has no checksum; compare that of " + unpinned.jar()
                + " with the one of its publisher and use the line: " + unpinned.line(), errors.get(1));
        assertEquals("libraries.txt:3: " + changed.jar() + " is not the pinned file; expected sha256:" + CHECKSUM
                + ", found sha256:" + changed.checksum(), errors.get(2));
        assertTrue(errors.get(3).startsWith("libraries.txt:4: cannot read " + broken.jar() + " as a JAR: "), errors::toString);
        assertFalse(errors.get(3).contains("sha256"), errors::toString);
    }

    @Test
    void declarationsAreNoClasses() throws Exception {
        Library first = library("first").source("module-info.java", "module first {}")
                .source("shared/package-info.java", "@Deprecated package shared;").install(stored);
        Library second = library("second").source("module-info.java", "module second {}")
                .source("shared/package-info.java", "@Deprecated package shared;").install(stored);
        list(first.line() + "\n" + second.line());

        assertEquals(Set.of(), read().packages());
    }

    /** The class of the third library exists only for newer versions of Java. */
    @Test
    void errorsInTheContentAreReportedTogether() throws Exception {
        Library first = library("first").source("shared/A.java", "package shared; class A { class Inner {} }").install(stored);
        Library second = library("second").source("shared/A.java", "package shared; class A { class Inner {} }")
                .source("jolt/extra/B.java", "package jolt.extra; class B {}")
                .source("jolt/api/C.java", "package jolt.api; class C {}")
                .resource("java/extra/D.class", "").install(stored);
        Library third = library("third").newerSource("shared/A.java", "package shared; class A {}").install(stored);
        Path broken = library("broken").install(stored).jar();
        Files.writeString(broken, "<html>");
        list(first.line() + "\n" + second.line() + "\n" + third.line() + "\ncom.acme:broken:1.0 sha256:"
                + LibraryBuilder.checksumOf(broken));

        List<String> errors = errors();
        assertTrue(errors.getFirst().startsWith("libraries.txt:4: cannot read " + broken + " as a JAR: "), errors::toString);
        assertEquals(List.of(
                "libraries.txt:2: com.acme:second:1.0 has packages that are reserved for the JDK or Jolt: [java.extra, jolt.api,"
                        + " jolt.extra]",
                "libraries.txt:2: com.acme:second:1.0 and com.acme:first:1.0 both have the class shared.A and 1 other",
                "libraries.txt:3: com.acme:third:1.0 and com.acme:first:1.0 both have the class shared.A",
                "libraries.txt:3: com.acme:third:1.0 and com.acme:second:1.0 both have the class shared.A"),
                errors.subList(1, errors.size()));
    }

    private LibraryBuilder library(String artifact) throws IOException { return new LibraryBuilder(directory, artifact); }

    private void list(String text) throws IOException { Files.writeString(root.resolve("libraries.txt"), text); }

    /** Nothing listens at the address of the repository. */
    private Libraries read() throws Exception {
        return Libraries.of(LibraryFile.in(root), stored, new LibraryRepository(
                URI.create("http://127.0.0.1:1/"), Duration.ofSeconds(10), Duration.ofSeconds(10), note -> {}));
    }

    private List<String> errors() { return assertThrows(LibraryException.class, this::read).errors(); }
}
