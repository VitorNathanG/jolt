package jolt.release;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import jolt.library.Libraries;
import jolt.library.Libraries.Library;

/** The copies of libraries in a directory beside a released JAR, which finds them there. */
final class LibraryCopies {
    private static final String SUFFIX = ".jar";

    /** The file is in the working directory of the build until it is moved to its place. */
    private record Copy(Library library, Path file, Path place) {}

    private final Path directory;
    private final List<Copy> copies;

    private LibraryCopies(Path directory, List<Copy> copies) {
        this.directory = directory;
        this.copies = copies;
    }

    /** Copies the libraries to the working directory, which must have the file system of the target, and checks them there. */
    static LibraryCopies prepare(Libraries libraries, Path working, Path target) throws BuildException, IOException {
        Path directory = target.resolveSibling(withoutSuffix(target) + "-libraries");
        List<Copy> copies = new ArrayList<>();
        for (Library library : libraries.all()) {
            // Errors of the compiler name this file. Libraries of two groups can have the same name.
            Path file = working.resolve("library-" + copies.size() + "-" + library.jar().getFileName());
            // Unlike a copy of the file, this gives it the permissions of an ordinary new one.
            try (InputStream content = Files.newInputStream(library.jar())) {
                Files.copy(content, file);
            }
            if (!library.isIn(file)) throw new BuildException(List.of(library.jar() + " changed during the build"));
            copies.add(new Copy(library, file, directory.resolve(withoutSuffix(library.jar()) + "-"
                    + library.checksum().substring(0, 12) + SUFFIX)));
        }
        return new LibraryCopies(directory, copies);
    }

    private static String withoutSuffix(Path file) {
        String name = file.getFileName().toString();
        return name.endsWith(SUFFIX) ? name.substring(0, name.length() - SUFFIX.length()) : name;
    }

    /** The checked files, in the order of the libraries, until they are published. */
    List<Path> files() { return copies.stream().map(Copy::file).toList(); }

    /** The addresses relative to the released JAR in the order of the libraries, for its manifest, if there are any. */
    Optional<String> classPath() {
        if (copies.isEmpty()) return Optional.empty();
        return Optional.of(copies.stream().map(copy -> escaped(directory) + "/" + escaped(copy.place()))
                .collect(Collectors.joining(" ")));
    }

    private static String escaped(Path file) {
        StringBuilder escaped = new StringBuilder();
        for (byte value : file.getFileName().toString().getBytes(StandardCharsets.UTF_8)) {
            boolean plain = value >= 'a' && value <= 'z' || value >= 'A' && value <= 'Z' || value >= '0' && value <= '9'
                    || value == '.' || value == '_' || value == '-';
            escaped.append(plain ? String.valueOf((char) value) : "%%%02X".formatted(value));
        }
        return escaped.toString();
    }

    /** Moves each copy to its place, unless the same content is there. Copies of earlier builds stay for their JARs. */
    void publish() throws IOException {
        if (copies.isEmpty()) return;
        Files.createDirectories(directory);
        for (Copy copy : copies)
            if (!Files.exists(copy.place()) || !copy.library().isIn(copy.place()))
                Files.move(copy.file(), copy.place(), StandardCopyOption.ATOMIC_MOVE);
    }
}
