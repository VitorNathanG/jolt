package jolt.source;

import java.nio.file.Path;
import java.util.Collections;
import java.util.Set;
import java.util.TreeSet;

/** Differences from one application graph to another, in sorted order. Added modules count as changed. */
public record SourceChanges(Set<String> changed, Set<String> removed, Set<Path> files) {
    public SourceChanges {
        changed = Collections.unmodifiableSet(new TreeSet<>(changed));
        removed = Collections.unmodifiableSet(new TreeSet<>(removed));
        files = Collections.unmodifiableSet(new TreeSet<>(files));
    }

    public boolean isEmpty() { return changed.isEmpty() && removed.isEmpty(); }
}
