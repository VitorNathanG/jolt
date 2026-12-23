package jolt.source;

import java.nio.file.Path;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/** Immutable source-level module discovered from one top-level directory, with sources and imports in sorted order. */
public record SourceModule(String name, Path directory, List<SourceFile> sources, Set<String> imports) {
    public SourceModule {
        sources = sources.stream().sorted(Comparator.comparing(SourceFile::path)).toList();
        imports = Collections.unmodifiableSet(new TreeSet<>(imports));
    }
}
