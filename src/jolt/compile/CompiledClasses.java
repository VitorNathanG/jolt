package jolt.compile;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Naming and discovery for compiled class files. */
public final class CompiledClasses {
    private static final String SUFFIX = ".class";
    static final String DECLARATION_NAME = "module-info";
    private static final String DECLARATION = DECLARATION_NAME + SUFFIX;

    private CompiledClasses() {}

    /** The files of the classes, without the module declaration, which cannot be loaded or redefined as a class. */
    public static List<Path> under(Path outputDirectory) throws IOException {
        return withDeclaration(outputDirectory).stream().filter(path -> !path.endsWith(DECLARATION)).toList();
    }

    /** The files of the classes and of the module declaration. */
    static List<Path> withDeclaration(Path outputDirectory) throws IOException {
        try (Stream<Path> files = Files.walk(outputDirectory)) {
            return files.filter(CompiledClasses::isClassFile).sorted().toList();
        }
    }

    static boolean isClassFile(Path file) { return file.toString().endsWith(SUFFIX); }

    /** The files of the classes and of the module declaration, by the binary names of their classes. */
    public static Map<String, Path> byName(Path outputDirectory) throws IOException {
        Map<String, Path> files = new TreeMap<>();
        for (Path file : withDeclaration(outputDirectory)) files.put(binaryName(outputDirectory, file), file);
        return files;
    }

    /** The file for a class. */
    static Path fileOf(String binaryName, Path outputDirectory) {
        return outputDirectory.resolve(binaryName.replace('.', File.separatorChar) + SUFFIX);
    }

    static Path declarationIn(Path outputDirectory) { return outputDirectory.resolve(DECLARATION); }

    /**
     * The written classes for which there is no file with their name. A file system that ignores case keeps the first
     * spelling of a directory or file, also when javac writes another package or class to it.
     */
    static Set<String> withoutFile(Set<String> written, Path outputDirectory) throws IOException {
        Set<String> missing = new TreeSet<>(written);
        for (Path file : withDeclaration(outputDirectory)) missing.remove(binaryName(outputDirectory, file));
        return missing;
    }

    /** The packages that have a class. */
    public static Set<String> packagesIn(Path outputDirectory) throws IOException {
        return under(outputDirectory).stream()
                .map(file -> binaryName(outputDirectory, file))
                .map(name -> name.substring(0, name.lastIndexOf('.')))
                .collect(Collectors.toCollection(TreeSet::new));
    }

    public static String binaryName(Path outputDirectory, Path classFile) {
        String relative = outputDirectory.relativize(classFile).toString();
        return relative.substring(0, relative.length() - SUFFIX.length())
                .replace(File.separatorChar, '.');
    }
}
