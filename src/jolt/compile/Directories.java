package jolt.compile;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

/** File system operations on directories with compilation output. */
public final class Directories {
    private Directories() {}

    public static Path recreate(Path directory) throws IOException {
        delete(directory);
        return Files.createDirectories(directory);
    }

    public static Path move(Path staged, Path target) throws IOException {
        if (Files.exists(target)) throw new IOException("output already exists: " + target);
        Files.createDirectories(target.getParent());
        return Files.move(staged, target);
    }

    public static void delete(Path path) throws IOException {
        if (!Files.exists(path)) return;
        try (Stream<Path> entries = Files.walk(path)) {
            for (Path entry : entries.sorted(Comparator.reverseOrder()).toList()) Files.delete(entry);
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }
}
