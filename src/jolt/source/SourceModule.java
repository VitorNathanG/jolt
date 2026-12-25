package jolt.source;

import java.nio.file.Path;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import javax.lang.model.SourceVersion;

/**
 * Immutable module of an application, with sources and imports in sorted order. The imports are the other modules that its sources
 * import or name, or that its declaration requires.
 *
 * @param mainPackage the longest package that is equal to or above all packages of the sources of the module without its tests, in which
 *     Jolt generates classes
 */
public record SourceModule(String name, String mainPackage, List<SourceFile> sources, Set<String> imports) {
    public SourceModule {
        sources = sources.stream().sorted(Comparator.comparing(SourceFile::path)).toList();
        imports = Collections.unmodifiableSet(new TreeSet<>(imports));
    }

    /** Nothing if no source declares a package, or if they have no common start. */
    static Optional<String> mainPackageOf(List<SourceFile> sources) {
        return packagesOf(sources).stream().map(name -> List.of(name.split("\\."))).reduce(SourceModule::commonStartOf)
                .filter(parts -> !parts.isEmpty()).map(parts -> String.join(".", parts));
    }

    private static List<String> commonStartOf(List<String> first, List<String> second) {
        int length = 0;
        while (length < Math.min(first.size(), second.size()) && first.get(length).equals(second.get(length))) length++;
        return first.subList(0, length);
    }

    static Set<String> packagesOf(List<SourceFile> sources) {
        return sources.stream().flatMap(source -> source.names().declaredPackage().stream()).collect(Collectors.toCollection(TreeSet::new));
    }

    /** Whether a directory name can also be the name of a Java module. */
    public static boolean isPossibleName(String name) {
        return SourceVersion.isIdentifier(name) && !SourceVersion.isKeyword(name)
                && ReservedPackages.reservationOf(name).isEmpty();
    }

    /** The module-info.java directly in the directory with the sources. */
    public Optional<SourceFile> declaration() {
        return sources.stream().filter(source -> declares(source, sources)).findFirst();
    }

    /** The module-info.java files in subdirectories. */
    public List<SourceFile> misplacedDeclarations() {
        return sources.stream()
                .filter(source -> source.isDeclaration() && !declares(source, sources))
                .toList();
    }

    /** Whether the source declares the module: its directory is that of all sources. */
    static boolean declares(SourceFile source, List<SourceFile> sources) {
        Path directory = source.path().getParent();
        return source.isDeclaration() && directory != null && directory.endsWith(SourceTree.MAIN)
                && sources.stream().allMatch(other -> other.path().startsWith(directory));
    }
}
