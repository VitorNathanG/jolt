package jolt.compile;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

/** Naming and discovery for compiled class files. */
public final class CompiledClasses {
    private static final String SUFFIX = ".class";

    private CompiledClasses() {}

    public static List<Path> under(Path outputDirectory) throws IOException {
        try (Stream<Path> files = Files.walk(outputDirectory)) {
            return files.filter(path -> path.toString().endsWith(SUFFIX)).sorted().toList();
        }
    }

    public static String binaryName(Path outputDirectory, Path classFile) {
        String relative = outputDirectory.relativize(classFile).toString();
        return relative.substring(0, relative.length() - SUFFIX.length())
                .replace(File.separatorChar, '.');
    }
}
