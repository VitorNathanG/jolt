package jolt.source;

import java.nio.file.Path;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import javax.lang.model.SourceVersion;

/**
 * Immutable source-level module discovered from one top-level directory, with sources and imports in sorted order. The
 * imports are the other modules that its sources import or name, or that its declaration requires.
 */
public record SourceModule(String name, List<SourceFile> sources, Set<String> imports) {
    public SourceModule {
        sources = sources.stream().sorted(Comparator.comparing(SourceFile::path)).toList();
        imports = Collections.unmodifiableSet(new TreeSet<>(imports));
    }

    /** Whether a directory name can also be the name of a Java module and of a package that a module can own. */
    public static boolean isPossibleName(String name) {
        return SourceVersion.isIdentifier(name) && !SourceVersion.isKeyword(name)
                && ReservedPackages.reservationOf(name).isEmpty();
    }

    /** The module-info.java directly in the directory of the module. */
    public Optional<SourceFile> declaration() {
        return sources.stream().filter(source -> declares(source, name, sources)).findFirst();
    }

    /** The module-info.java files in subdirectories. */
    public List<SourceFile> misplacedDeclarations() {
        return sources.stream()
                .filter(source -> source.isDeclaration() && !declares(source, name, sources))
                .toList();
    }

    /** Whether the source declares the module: its directory has the name of the module and contains all its sources. */
    static boolean declares(SourceFile source, String module, List<SourceFile> sources) {
        Path directory = source.path().getParent();
        return source.isDeclaration() && directory != null && directory.endsWith(module)
                && sources.stream().allMatch(other -> other.path().startsWith(directory));
    }
}
