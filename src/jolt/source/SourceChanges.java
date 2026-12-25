package jolt.source;

import java.nio.file.Path;
import java.util.Collections;
import java.util.Set;
import java.util.TreeSet;

/**
 * Differences from one application graph to another, in sorted order.
 *
 * @param changed modules with other sources or imports, and added ones
 * @param resourceFiles modules of both graphs with other resource files
 * @param files the paths of all sources and resource files that differ
 */
public record SourceChanges(Set<String> changed, Set<String> removed, Set<String> resourceFiles, Set<Path> files) {
    public SourceChanges {
        changed = Collections.unmodifiableSet(new TreeSet<>(changed));
        removed = Collections.unmodifiableSet(new TreeSet<>(removed));
        resourceFiles = Collections.unmodifiableSet(new TreeSet<>(resourceFiles));
        files = Collections.unmodifiableSet(new TreeSet<>(files));
    }

    public boolean isEmpty() { return changed.isEmpty() && removed.isEmpty() && resourceFiles.isEmpty(); }
}
