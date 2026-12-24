package jolt.source;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/** The directory whose subdirectories are the modules of an application. */
public final class SourceRoot {
    private SourceRoot() {}

    /** Resolves links, because the watcher does not follow a link given as its root. */
    public static Path of(String path) throws IOException {
        Path root = Path.of(path).toAbsolutePath();
        if (!Files.exists(root)) throw new IllegalArgumentException("source root not found: " + root);
        if (!Files.isDirectory(root)) throw new IllegalArgumentException("source root is not a directory: " + root);
        return root.toRealPath();
    }

    /** The message about a root in which there is no module. */
    public static String withoutModules(Path root) {
        return "no modules in " + root + " — each directory with Java files is a module";
    }

    /** Names the links to directories, which are not read as modules. */
    public static Optional<String> noteAboutLinks(Path root) throws IOException {
        try (Stream<Path> entries = Files.list(root)) {
            List<String> links = entries.filter(entry -> Files.isSymbolicLink(entry) && Files.isDirectory(entry))
                    .map(entry -> entry.getFileName().toString())
                    .sorted()
                    .toList();
            return links.isEmpty() ? Optional.empty() : Optional.of(
                    "ignored links to directories: " + links + " — a module must be a directory itself");
        }
    }
}
