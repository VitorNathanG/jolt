package jolt.source;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * The Java files of an application, found by the names in the directories, which are exact also on a file system that ignores case. Hidden files
 * and directories, tests, and source that Jolt generates are left out.
 *
 * @param modules the files in {@code src/main/java} of each directory in the root that has any there
 * @param outside the files anywhere else
 * @param links the links to directories in places where sources can be, which are not followed
 */
record SourceTree(Map<String, List<Path>> modules, List<Path> outside, List<Path> links) {
    /** The directory with the sources of a module, below that of the module. */
    static final Path MAIN = Path.of("src", "main", "java");
    private static final Path TESTS = Path.of("src", "test");

    static SourceTree of(Path root) throws IOException {
        SourceTree tree = new SourceTree(new TreeMap<>(), new ArrayList<>(), new ArrayList<>());
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
                return isSkipped(root, directory) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }

            /** A directory is opened before it can be skipped. */
            @Override
            public FileVisitResult visitFileFailed(Path file, IOException failure) throws IOException {
                if (isSkipped(root, file)) return FileVisitResult.CONTINUE;
                throw failure;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                if (isLeftOut(file)) return FileVisitResult.CONTINUE;
                if (attributes.isSymbolicLink() && Files.isDirectory(file)) {
                    if (canHaveSources(root, file)) tree.links.add(file);
                } else if (SourceFile.isSource(file)) tree.add(root, file);
                return FileVisitResult.CONTINUE;
            }
        });
        return tree;
    }

    Stream<Path> files() { return Stream.concat(modules.values().stream().flatMap(List::stream), outside.stream()); }

    private static boolean isSkipped(Path root, Path path) {
        if (path.equals(root)) return false;
        return isLeftOut(path) || root.relativize(path).getNameCount() == 3 && belowModule(root, path).equals(TESTS);
    }

    /** Whether the name of a file or directory excludes it, wherever it is below the root. */
    static boolean isLeftOut(Path path) {
        String name = path.getFileName().toString();
        return name.startsWith(".") || name.equals(SourceFile.GENERATED);
    }

    private void add(Path root, Path file) {
        if (root.relativize(file).getNameCount() > 1 && belowModule(root, file).startsWith(MAIN))
            modules.computeIfAbsent(root.relativize(file).getName(0).toString(), _ -> new ArrayList<>()).add(file);
        else outside.add(file);
    }

    private static boolean canHaveSources(Path root, Path link) {
        if (root.relativize(link).getNameCount() == 1) return true;
        Path below = belowModule(root, link);
        return MAIN.startsWith(below) || below.startsWith(MAIN);
    }

    /** The path below the directory in the root in which the file is. */
    private static Path belowModule(Path root, Path file) {
        Path relative = root.relativize(file);
        return relative.subpath(1, relative.getNameCount());
    }
}
