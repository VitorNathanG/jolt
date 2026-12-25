package jolt.source;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/**
 * Places for the files of an application, which tests name by the module and the path in the package with its name, as in
 * {@code state/Store.java}. A file without a module is directly in the root, one that starts with {@code ../} is outside of it, and {@code module-info.java} in no package.
 */
public final class ModuleFiles {
    private ModuleFiles() {}

    public static Path source(Path root, String file) { return in(root, file, "main/java"); }

    public static Path test(Path root, String file) { return in(root, file, file.endsWith(".java") ? "test/java" : "test/resources"); }

    /** The name is that for lookups. */
    public static Path resource(Path root, String module, String name) {
        return root.resolve(module).resolve("src/main/resources").resolve(name);
    }

    public static Path writeResource(Path root, String module, String name, String text) throws IOException {
        Path path = resource(root, module, name);
        Files.createDirectories(path.getParent());
        return Files.writeString(path, text);
    }

    /** Creates the directories of a source and returns the file. */
    public static Path write(Path root, String file, String text) throws IOException {
        Path path = source(root, file);
        Files.createDirectories(path.getParent());
        return Files.writeString(path, text);
    }

    /** A module whose generated classes are in the package with its name if its sources share no other. */
    public static SourceModule module(String name, List<SourceFile> sources, Set<String> imports) {
        return new SourceModule(name, SourceModule.mainPackageOf(sources).orElse(name), sources, imports);
    }

    private static Path in(Path root, String file, String kind) {
        int end = file.indexOf('/');
        if (end < 0 || file.startsWith("../")) return root.resolve(file);
        String module = file.substring(0, end);
        Path directory = root.resolve(module).resolve("src").resolve(kind);
        return directory.resolve(file.endsWith("/module-info.java") && file.indexOf('/', end + 1) < 0 ? file.substring(end + 1) : file);
    }
}
