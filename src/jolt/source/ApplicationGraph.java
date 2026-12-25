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

/**
 * Validated snapshot of the source-module DAG used by one reload transaction.
 *
 * @param resources the resource files of the modules that have any
 */
public record ApplicationGraph(Map<String, SourceModule> modules, List<String> order, Map<String, List<ResourceFile>> resources) {
    public ApplicationGraph {
        modules = Collections.unmodifiableMap(new TreeMap<>(modules));
        order = List.copyOf(order);
        resources = Collections.unmodifiableMap(new TreeMap<>(resources));
    }

    public static ApplicationGraph empty() { return new ApplicationGraph(Map.of(), List.of(), Map.of()); }

    public static ApplicationGraph scan(Path root) throws IOException {
        return ApplicationSources.read(root).graph();
    }

    public SourceModule module(String name) { return modules.get(name); }
    /** Sorted by their names. Empty for a module that is not in this graph. */
    public List<ResourceFile> resourcesOf(String module) { return resources.getOrDefault(module, List.of()); }
    public Set<String> names() { return modules.keySet(); }
    public Set<String> dependenciesOf(String module) { return SourceGraph.dependenciesOf(modules, module); }
    public Set<String> dependentsOf(Set<String> modules) { return SourceGraph.dependentsOf(this.modules, modules); }
    public String description() { return SourceGraph.describe(modules); }

    /** Whether both have the same modules, and each of them can use the same others, directly or not. */
    public boolean sameStructureAs(ApplicationGraph other) {
        return names().equals(other.names())
                && names().stream().allMatch(module -> dependenciesOf(module).equals(other.dependenciesOf(module)));
    }

    /** Compares module names, imports, the paths and text of every source file, and the resource files. */
    public SourceChanges changesTo(ApplicationGraph candidate) {
        Set<String> changed = candidate.modules.values().stream()
                .filter(module -> !module.equals(modules.get(module.name())))
                .map(SourceModule::name)
                .collect(Collectors.toSet());
        Set<String> removed = new TreeSet<>(names());
        removed.removeAll(candidate.names());
        Set<String> resources = candidate.names().stream().filter(names()::contains)
                .filter(module -> !candidate.resourcesOf(module).equals(resourcesOf(module))).collect(Collectors.toSet());
        return new SourceChanges(changed, removed, resources, ApplicationSources.of(candidate).filesChangedFrom(this));
    }

    /** Whether a module of this graph has other sources in the running graph, or does not exist there. */
    public boolean edits(String module, ApplicationGraph running) {
        return !running.names().contains(module)
                || !module(module).sources().equals(running.module(module).sources());
    }

    /** This graph with the running files of one module, or without the module if it is not running. */
    public ApplicationGraph withoutEditsTo(String module, ApplicationGraph running) {
        return ApplicationSources.of(this).withoutEditsTo(Set.of(module), running).graph();
    }
}
