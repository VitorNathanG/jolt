package jolt.release;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import jolt.compile.GeneratedCompiler;
import jolt.model.ModuleModel;

/** The generated source in a directory beside a released JAR. It is only for people. */
final class SourceCopies {
    private final Path directory;
    private final Path sourceRoot;
    private final Consumer<String> notes;

    SourceCopies(Path target, Path sourceRoot, Consumer<String> notes) {
        this.directory = target.resolveSibling(LibraryCopies.withoutSuffix(target) + "-source");
        this.sourceRoot = sourceRoot;
        this.notes = notes;
    }

    /** A failure does not stop the release, which works without the source. */
    void publish(Map<String, String> sources) {
        try {
            replace(sources);
        } catch (IOException | UncheckedIOException failure) {
            notes.accept("did not write all of the generated source to " + directory + ": " + failure);
        }
    }

    /**
     * Deletes source of earlier builds, but no file with a name that Jolt does not generate. Writes nothing among the sources of the
     * application, because the next build would read it as one of them.
     */
    private void replace(Map<String, String> sources) throws IOException {
        // The real path shows where a link leads, and the name of the directory if the file system ignores case.
        Path real = Files.exists(directory) ? directory.toRealPath() : directory;
        if (real.startsWith(sourceRoot) || sourceRoot.startsWith(real)) {
            notes.accept("did not write the generated source to " + directory + ", because the source root of the application is there");
            return;
        }
        Files.createDirectories(real);
        Set<Path> written = sources.keySet().stream().map(name -> GeneratedCompiler.fileOf(name, real)).collect(Collectors.toSet());
        List<Path> earlier;
        try (Stream<Path> files = Files.walk(real)) {
            earlier = files.filter(file -> isGenerated(real.relativize(file)) && !written.contains(file)).toList();
        }
        for (Path file : earlier) Files.delete(file);
        GeneratedCompiler.write(sources, real);
    }

    private static boolean isGenerated(Path file) {
        return file.endsWith(ModuleModel.BOOTSTRAP + ".java") || file.startsWith(ApplicationSource.DIRECTORY) && file.toString().endsWith(".java");
    }
}
