package jolt;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

/** Filesystem operations used to stage and atomically promote compilation output. */
final class Directories {
    private Directories() {}

    static Path recreate(Path directory) throws IOException {
        delete(directory);
        return Files.createDirectories(directory);
    }

    static void replace(Path target, Path staged) throws IOException {
        delete(target);
        Files.createDirectories(target.getParent());
        Files.move(staged, target);
    }

    private static void delete(Path path) throws IOException {
        if (!Files.exists(path)) return;
        try (Stream<Path> entries = Files.walk(path)) {
            for (Path entry : entries.sorted(Comparator.reverseOrder()).toList()) Files.delete(entry);
        }
    }
}
