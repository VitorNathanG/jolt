package jolt;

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
record ApplicationGraph(Map<String, SourceModule> modules, List<String> order) {
    ApplicationGraph {
        modules = Collections.unmodifiableMap(new TreeMap<>(modules));
        order = List.copyOf(order);
    }

    static ApplicationGraph empty() { return new ApplicationGraph(Map.of(), List.of()); }

    static ApplicationGraph scan(Path root) throws IOException {
        Map<String, SourceModule> modules = SourceGraph.scan(root);
        return new ApplicationGraph(modules, SourceGraph.topologicalOrder(modules));
    }

    SourceModule module(String name) { return modules.get(name); }
    Set<String> names() { return modules.keySet(); }
    Set<String> dependenciesOf(String module) { return SourceGraph.dependenciesOf(modules, module); }
    Set<String> dependentsOf(Set<String> modules) { return SourceGraph.dependentsOf(this.modules, modules); }
    String description() { return SourceGraph.describe(modules); }

    boolean sameStructureAs(ApplicationGraph other) {
        return modules.keySet().equals(other.modules.keySet())
                && modules.values().stream().allMatch(module ->
                module.imports().equals(other.modules.get(module.name()).imports()));
    }

    Set<String> changedModules(Set<Path> changedPaths) {
        return modules.values().stream()
                .filter(module -> changedPaths.stream().anyMatch(path -> path.startsWith(module.directory())))
                .map(SourceModule::name)
                .collect(Collectors.toCollection(TreeSet::new));
    }
}
