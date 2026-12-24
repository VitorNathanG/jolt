package jolt.library;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import jolt.library.LibraryBuilder.Library;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Downloads libraries from a server on this machine. */
class LibraryDownloadTest {
    private static final String CHECKSUM = "0123456789abcdef".repeat(4);

    @TempDir
    private Path directory;
    private Path root;
    private Path stored;
    private Path place;
    private Library library;
    private byte[] content;
    private final List<String> log = new ArrayList<>();

    @BeforeEach
    void createLibrary() throws IOException {
        root = Files.createDirectory(directory.resolve("source"));
        stored = directory.resolve("libraries");
        place = stored.resolve("com.acme/base/1.0/base-1.0.jar");
        library = new LibraryBuilder(directory, "base").source("base/A.java", "package base; public class A {}")
                .install(directory.resolve("published"));
        content = Files.readAllBytes(library.jar());
    }

    @Test
    void missingLibraryIsDownloadedOnce() throws Exception {
        list(library.line());
        try (var server = new FixedAnswerServer("200 OK\nContent-Length: " + content.length, content, false)) {
            for (int start = 0; start < 2; start++)
                assertEquals(List.of(new Libraries.Library(place, library.checksum())), read(server).all());

            assertEquals(List.of("GET /maven2/com/acme/base/1.0/base-1.0.jar HTTP/1.1"), server.requests());
            assertEquals(List.of("downloading com.acme:base:1.0 from " + address(server)), log);
        }
        assertEquals(List.of(place), storedFiles());
        assertArrayEquals(content, Files.readAllBytes(place));
    }

    @Test
    void libraryWithoutTheRightChecksumIsNotKept() throws Exception {
        try (var server = new FixedAnswerServer("200 OK\nContent-Length: " + content.length, content, false)) {
            list(library.name());
            assertEquals(List.of("libraries.txt:1: com.acme:base:1.0 has no checksum; compare that of " + address(server)
                    + " with the one of its publisher and use the line: " + library.line()), errors(server));
            assertEquals(List.of(), storedFiles());

            list(library.name() + " sha256:" + CHECKSUM);
            assertEquals(List.of("libraries.txt:1: " + address(server) + " is not the pinned file; expected sha256:" + CHECKSUM
                    + ", found sha256:" + library.checksum()), errors(server));
            assertEquals(List.of(), storedFiles());
        }
    }

    /** Resolving such a group as a relative address would leave the directory or the server of the repository. */
    @ParameterizedTest
    @CsvSource({".acme, //acme", "..acme, ///acme"})
    void everyGroupIsBelowTheAddressOfTheRepository(String group, String path) throws Exception {
        list(group + ":base:1.0");
        try (var server = new FixedAnswerServer("404 Not Found\nContent-Length: 0", new byte[0], false)) {
            assertEquals(1, errors(server).size());
            assertEquals(List.of("GET /maven2" + path + "/base/1.0/base-1.0.jar HTTP/1.1"), server.requests());
        }
    }

    @Test
    void brokenLinkAtThePlaceIsNotReplaced() throws Exception {
        Files.createDirectories(place.getParent());
        Files.createSymbolicLink(place, directory.resolve("absent.jar"));
        list(library.line());
        try (var server = new FixedAnswerServer("200 OK\nContent-Length: " + content.length, content, false)) {
            assertEquals(List.of("libraries.txt:1: cannot read " + place + " as a JAR: java.nio.file.NoSuchFileException: "
                    + place), errors(server));
            assertEquals(List.of(), server.requests());
        }
        assertTrue(Files.isSymbolicLink(place));
    }

    /** Each body has three bytes. */
    @ParameterizedTest
    @CsvSource({
            "404 Not Found, 3, false, java.io.IOException: status 404",
            "302 Found, 3, false, java.io.IOException: status 302",
            "200 OK, 3, false, java.util.zip.ZipException: zip END header not found",
            "200 OK, 10, false, java.io.IOException: Premature EOF",
            "200 OK, 10, true, java.net.SocketTimeoutException: Read timed out"})
    void failedDownloadIsAnErrorAndLeavesNoFile(String status, int length, boolean staysOpen, String reason) throws Exception {
        list(library.name());
        String head = status + "\nLocation: /other\nContent-Length: " + length;
        try (var server = new FixedAnswerServer(head, new byte[3], staysOpen)) {
            assertEquals(List.of("libraries.txt:1: cannot download com.acme:base:1.0 from " + address(server) + ": " + reason
                    + "; place its JAR at " + place),
                    // The server ends an open connection only after the download.
                    assertTimeoutPreemptively(Duration.ofSeconds(20),
                            () -> errors(server, Duration.ofMillis(staysOpen ? 500 : 10_000))));
            assertEquals(1, server.requests().size(), server.requests()::toString);
        }
        assertEquals(List.of(), storedFiles());
    }

    private void list(String text) throws IOException { Files.writeString(root.resolve("libraries.txt"), text); }

    private static String repository(FixedAnswerServer server) { return "http://127.0.0.1:" + server.port() + "/maven2/"; }

    private static String address(FixedAnswerServer server) {
        return repository(server) + "com/acme/base/1.0/base-1.0.jar";
    }

    private Libraries read(FixedAnswerServer server) throws Exception { return read(server, Duration.ofSeconds(10)); }

    /** The limit for a connection is longer than any test waits, so it cannot end a download. */
    private Libraries read(FixedAnswerServer server, Duration readLimit) throws Exception {
        return Libraries.of(LibraryFile.in(root), stored, new LibraryRepository(
                URI.create(repository(server)), Duration.ofMinutes(1), readLimit, log::add));
    }

    private List<String> errors(FixedAnswerServer server) { return errors(server, Duration.ofSeconds(10)); }

    private List<String> errors(FixedAnswerServer server, Duration readLimit) {
        return assertThrows(LibraryException.class, () -> read(server, readLimit)).errors();
    }

    private List<Path> storedFiles() throws IOException {
        try (Stream<Path> files = Files.walk(stored)) {
            return files.filter(Files::isRegularFile).toList();
        }
    }
}
