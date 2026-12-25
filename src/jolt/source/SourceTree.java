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
 * The Java files and resource files of an application, found by the names in the directories, which are exact also on a file system that
 * ignores case. Hidden files and directories, tests, and source that Jolt generates are left out.
 *
 * @param modules the files in {@code src/main/java} of each directory in the root that has any there
 * @param resources the files in {@code src/main/resources} of each directory in the root that has any there, also without Java files
 * @param outside the Java files anywhere else
 * @param withoutModule the files in {@code src/main/resources} of the root itself
 * @param links the links to directories in places where sources or resource files can be, which are not followed
 */
record SourceTree(Map<String, List<Path>> modules, Map<String, List<Path>> resources, List<Path> outside, List<Path> withoutModule,
                  List<Path> links) {
    /** The directory with the sources of a module, below that of the module. */
    static final Path MAIN = Path.of("src", "main", "java");
    /** The directory with the resource files of a module, below that of the module. */
    static final Path RESOURCES = Path.of("src", "main", "resources");
    private static final Path TESTS = Path.of("src", "test");

    static SourceTree of(Path root) throws IOException {
        SourceTree tree = new SourceTree(new TreeMap<>(), new TreeMap<>(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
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
                    if (canHaveFiles(root, file)) tree.links.add(file);
                } else if (SourceFile.isSource(file)) tree.addSource(root, file);
                else tree.addResource(root, file);
                return FileVisitResult.CONTINUE;
            }
        });
        return tree;
    }

    /** All files that a reload reads or rejects. */
    Stream<Path> files() {
        return Stream.of(modules.values().stream().flatMap(List::stream), resources.values().stream().flatMap(List::stream), outside.stream(),
                withoutModule.stream()).flatMap(files -> files);
    }

    private static boolean isSkipped(Path root, Path path) {
        if (path.equals(root)) return false;
        return isLeftOut(path) || root.relativize(path).getNameCount() == 3 && belowModule(root, path).equals(TESTS);
    }

    /** Whether the name of a file or directory excludes it, wherever it is below the root. */
    static boolean isLeftOut(Path path) {
        String name = path.getFileName().toString();
        return name.startsWith(".") || name.equals(SourceFile.GENERATED);
    }

    /** Whether a file is in the directory with the resource files of a directory in the root, or in that of the root itself. */
    static boolean isInResources(Path root, Path file) {
        return isBelow(root, file, RESOURCES) || isBelow(root.relativize(file), RESOURCES);
    }

    private void addSource(Path root, Path file) {
        if (isBelow(root, file, MAIN)) add(modules, root, file);
        else outside.add(file);
    }

    /** A regular file or a link to one. Other files have no meaning. */
    private void addResource(Path root, Path file) {
        if (!isInResources(root, file) || !Files.isRegularFile(file)) return;
        if (isBelow(root, file, RESOURCES)) add(resources, root, file);
        else withoutModule.add(file);
    }

    private static void add(Map<String, List<Path>> files, Path root, Path file) {
        files.computeIfAbsent(root.relativize(file).getName(0).toString(), _ -> new ArrayList<>()).add(file);
    }

    private static boolean isBelow(Path root, Path file, Path directory) {
        return root.relativize(file).getNameCount() > 1 && isBelow(belowModule(root, file), directory);
    }

    /** Whether a relative path leads into the directory, and not only to it. */
    private static boolean isBelow(Path path, Path directory) {
        return path.startsWith(directory) && path.getNameCount() > directory.getNameCount();
    }

    private static boolean canHaveFiles(Path root, Path link) {
        if (root.relativize(link).getNameCount() == 1) return true;
        Path below = belowModule(root, link);
        return Stream.of(MAIN, RESOURCES).anyMatch(directory -> directory.startsWith(below) || below.startsWith(directory));
    }

    /** The path below the directory in the root in which the file is. */
    private static Path belowModule(Path root, Path file) {
        Path relative = root.relativize(file);
        return relative.subpath(1, relative.getNameCount());
    }
}
