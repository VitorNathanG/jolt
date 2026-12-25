package jolt.source;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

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
        return "no modules in " + root + " — each directory with Java files in " + SourceTree.MAIN + " is a module";
    }

    /** Whether a new file at this place would be a resource file. */
    public static boolean isInResources(Path root, Path file) { return file.startsWith(root) && SourceTree.isInResources(root, file); }

    /** Names the links to directories where sources or resource files can be, which are not read. */
    public static Optional<String> noteAboutLinks(Path root) throws IOException {
        List<String> links = SourceTree.of(root).links().stream().map(link -> root.relativize(link).toString()).sorted().toList();
        return links.isEmpty() ? Optional.empty() : Optional.of(
                "ignored links to directories: " + links + " — a module, its sources and its resource files must be in directories themselves");
    }
}
