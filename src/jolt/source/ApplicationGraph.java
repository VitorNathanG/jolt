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
        Map<String, SourceModule> modules = SourceGraph.scan(root);
        return new ApplicationGraph(modules, SourceGraph.topologicalOrder(modules));
    }

    public SourceModule module(String name) { return modules.get(name); }
    public Set<String> names() { return modules.keySet(); }
    public Set<String> dependenciesOf(String module) { return SourceGraph.dependenciesOf(modules, module); }
    public Set<String> dependentsOf(Set<String> modules) { return SourceGraph.dependentsOf(this.modules, modules); }
    public String description() { return SourceGraph.describe(modules); }

    public boolean sameStructureAs(ApplicationGraph other) {
        return modules.keySet().equals(other.modules.keySet())
                && modules.values().stream().allMatch(module ->
                module.imports().equals(other.modules.get(module.name()).imports()));
    }

    public Set<String> changedModules(Set<Path> changedPaths) {
        return modules.values().stream()
                .filter(module -> changedPaths.stream().anyMatch(path -> path.startsWith(module.directory())))
                .map(SourceModule::name)
                .collect(Collectors.toCollection(TreeSet::new));
    }
}
