package jolt.source;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/** Immutable source-level module discovered from one top-level directory. */
public record SourceModule(String name, Path directory, List<Path> sources, Set<String> imports) {}
