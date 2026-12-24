package jolt.source;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.TreeMap;
import java.util.stream.Collectors;

/** Validated snapshot of the source-module DAG used by one reload transaction. */
public record ApplicationGraph(Map<String, SourceModule> modules, List<String> order) {
    public ApplicationGraph {
        modules = Collections.unmodifiableMap(new TreeMap<>(modules));
        order = List.copyOf(order);
    }

    public static ApplicationGraph empty() { return new ApplicationGraph(Map.of(), List.of()); }

    public static ApplicationGraph scan(Path root) throws IOException {
        return ApplicationSources.read(root).graph();
    }

    public SourceModule module(String name) { return modules.get(name); }
    public Set<String> names() { return modules.keySet(); }
    public Set<String> dependenciesOf(String module) { return SourceGraph.dependenciesOf(modules, module); }
    public Set<String> dependentsOf(Set<String> modules) { return SourceGraph.dependentsOf(this.modules, modules); }
    public String description() { return SourceGraph.describe(modules); }

    /** Whether both have the same modules, and each of them can use the same others, directly or not. */
    public boolean sameStructureAs(ApplicationGraph other) {
        return names().equals(other.names())
                && names().stream().allMatch(module -> dependenciesOf(module).equals(other.dependenciesOf(module)));
    }

    /** Compares module names, imports, and the paths and text of every source file. */
    public SourceChanges changesTo(ApplicationGraph candidate) {
        Set<String> changed = candidate.modules.values().stream()
                .filter(module -> !module.equals(modules.get(module.name())))
                .map(SourceModule::name)
                .collect(Collectors.toSet());
        Set<String> removed = new TreeSet<>(names());
        removed.removeAll(candidate.names());
        return new SourceChanges(changed, removed, ApplicationSources.of(candidate).filesChangedFrom(this));
    }

    /** Whether a module of this graph has other sources in the running graph, or does not exist there. */
    public boolean edits(String module, ApplicationGraph running) {
        return !running.names().contains(module)
                || !module(module).sources().equals(running.module(module).sources());
    }

    /** This graph with the running sources of one module, or without the module if it is not running. */
    public ApplicationGraph withoutEditsTo(String module, ApplicationGraph running) {
        return ApplicationSources.of(this).withoutEditsTo(Set.of(module), running).graph();
    }
}
