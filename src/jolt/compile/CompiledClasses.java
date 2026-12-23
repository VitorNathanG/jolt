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
    private static final String DECLARATION = "module-info" + SUFFIX;

    private CompiledClasses() {}

    /** The files of the classes, without the module declaration, which cannot be loaded or redefined as a class. */
    public static List<Path> under(Path outputDirectory) throws IOException {
        return withDeclaration(outputDirectory).stream().filter(path -> !path.endsWith(DECLARATION)).toList();
    }

    /** The files of the classes and of the module declaration. */
    static List<Path> withDeclaration(Path outputDirectory) throws IOException {
        try (Stream<Path> files = Files.walk(outputDirectory)) {
            return files.filter(path -> path.toString().endsWith(SUFFIX)).sorted().toList();
        }
    }

    static Path declarationIn(Path outputDirectory) { return outputDirectory.resolve(DECLARATION); }

    public static String binaryName(Path outputDirectory, Path classFile) {
        String relative = outputDirectory.relativize(classFile).toString();
        return relative.substring(0, relative.length() - SUFFIX.length())
                .replace(File.separatorChar, '.');
    }
}
