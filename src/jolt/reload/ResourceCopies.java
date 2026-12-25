package jolt.reload;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import jolt.runtime.ModuleLayers;
import jolt.source.ApplicationGraph;
import jolt.source.ResourceFile;

/**
 * The copies of resource files that the modules of one candidate read, so that later edits do not change what a version finds. Each module
 * has a complete directory, in which the files keep their places. A module with the files of its running version uses the directory of that one.
 */
final class ResourceCopies {
    private final Path root;
    private final Map<String, Map<String, Path>> files = new HashMap<>();
    /** The new directories, also one that is not complete. */
    private final List<Path> created = new ArrayList<>();

    /** Nothing else may be in the directory. */
    ResourceCopies(Path root) { this.root = root; }

    /** Makes the copies for some modules of a graph. Fails if a file changed since it was read. */
    void create(Collection<String> modules, ApplicationGraph graph, ApplicationGraph running, ModuleLayers layers) throws IOException {
        for (String module : modules) {
            boolean unchanged = running.names().contains(module) && graph.resourcesOf(module).equals(running.resourcesOf(module));
            files.put(module, unchanged ? layers.resourcesOf(module) : copy(module, graph, running, layers));
        }
    }

    private Map<String, Path> copy(String module, ApplicationGraph graph, ApplicationGraph running, ModuleLayers layers) throws IOException {
        List<ResourceFile> wanted = graph.resourcesOf(module);
        if (wanted.isEmpty()) return Map.of();
        Map<String, Path> runningCopies = running.resourcesOf(module).isEmpty() ? Map.of() : layers.resourcesOf(module);
        Path directory = root.resolve(module + "-" + System.nanoTime());
        created.add(directory);
        Files.createDirectories(root);
        fill(directory, 0, wanted, running.resourcesOf(module), runningCopies);
        return wanted.stream().collect(Collectors.toMap(ResourceFile::name, file -> directory.resolve(file.relativePath())));
    }

    /**
     * Creates a directory for the wanted files, which all have it at this depth of their paths. The running files are those of the running
     * version at the same place. A directory below with equal files becomes a link to the one of that version, which stays as long as this one.
     * Fails if the file system treats the names of two directories as equal.
     */
    private static void fill(Path directory, int depth, List<ResourceFile> wanted, List<ResourceFile> running, Map<String, Path> runningCopies)
            throws IOException {
        Files.createDirectory(directory);
        Map<Path, List<ResourceFile>> runningEntries = entriesAt(depth, running);
        for (var entry : entriesAt(depth, wanted).entrySet()) {
            Path place = directory.resolve(entry.getKey());
            List<ResourceFile> files = entry.getValue();
            List<ResourceFile> runningFiles = runningEntries.getOrDefault(entry.getKey(), List.of());
            boolean equal = files.equals(runningFiles);
            if (files.getFirst().relativePath().getNameCount() == depth + 1) {
                if (equal) link(place, runningCopies.get(files.getFirst().name()));
                else write(place, files.getFirst());
            } else if (!equal || !linkDirectory(place, directoryAt(depth, files.getFirst(), runningCopies))) {
                // The running version can have a file in the place of this directory.
                fill(place, depth + 1, files, runningFiles.stream().filter(file -> file.relativePath().getNameCount() > depth + 1).toList(),
                        runningCopies);
            }
        }
    }

    /** The files by the part of their paths at this depth, each list in the order of the names. */
    private static Map<Path, List<ResourceFile>> entriesAt(int depth, List<ResourceFile> files) {
        return files.stream().collect(Collectors.groupingBy(file -> file.relativePath().getName(depth)));
    }

    /** The directory that is this part of the path of a running copy. */
    private static Path directoryAt(int depth, ResourceFile file, Map<String, Path> runningCopies) {
        Path directory = runningCopies.get(file.name());
        for (int level = file.relativePath().getNameCount(); level > depth + 1; level--) directory = directory.getParent();
        return directory;
    }

    /** Returns false if the file system has no such links. Resolves those in the path of the existing directory, so that they do not form chains. */
    private static boolean linkDirectory(Path place, Path existing) throws IOException {
        Path target = existing.toRealPath();
        try {
            Files.createSymbolicLink(place, target);
            return true;
        } catch (IOException | UnsupportedOperationException e) {
            return false;
        }
    }

    /** Never replaces a file, because the file system can treat two names as equal. */
    private static void write(Path copy, ResourceFile file) throws IOException {
        try (OutputStream content = Files.newOutputStream(copy, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            file.copyTo(content);
        }
    }

    /** Some file systems have no links, or allow only a certain number for each file. */
    private static void link(Path copy, Path existing) throws IOException {
        try {
            Files.createLink(copy, existing);
        } catch (IOException | UnsupportedOperationException e) {
            Files.copy(existing, copy);
        }
    }

    /** The copies of a module by the names of the files. */
    Map<String, Path> of(String module) { return files.get(module); }

    List<Path> created() { return created; }
}
