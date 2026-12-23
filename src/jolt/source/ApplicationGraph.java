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
import java.util.stream.Stream;

/** Validated snapshot of the source-module DAG used by one reload transaction. */
public record ApplicationGraph(Map<String, SourceModule> modules, List<String> order) {
    public ApplicationGraph {
        modules = Collections.unmodifiableMap(new TreeMap<>(modules));
        order = List.copyOf(order);
    }

    public static ApplicationGraph empty() { return new ApplicationGraph(Map.of(), List.of()); }

    public static ApplicationGraph scan(Path root) throws IOException {
        return of(SourceGraph.scan(root));
    }

    private static ApplicationGraph of(Map<String, SourceModule> modules) {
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

    /** Compares module names, imports, and the paths and text of every source file. */
    public SourceChanges changesTo(ApplicationGraph candidate) {
        Set<String> changed = candidate.modules.values().stream()
                .filter(module -> !module.equals(modules.get(module.name())))
                .map(SourceModule::name)
                .collect(Collectors.toSet());
        Set<String> removed = new TreeSet<>(names());
        removed.removeAll(candidate.names());
        Set<SourceFile> before = sources();
        Set<SourceFile> after = candidate.sources();
        Set<Path> files = Stream.concat(
                        before.stream().filter(source -> !after.contains(source)),
                        after.stream().filter(source -> !before.contains(source)))
                .map(SourceFile::path)
                .collect(Collectors.toSet());
        return new SourceChanges(changed, removed, files);
    }

    /** Whether a module of this graph has other sources in the running graph, or does not exist there. */
    public boolean edits(String module, ApplicationGraph running) {
        return !running.names().contains(module)
                || !module(module).sources().equals(running.module(module).sources());
    }

    /** This graph with the running sources of one module, or without the module if it is not running. */
    public ApplicationGraph withoutEditsTo(String module, ApplicationGraph running) {
        Map<String, List<SourceFile>> sources = new TreeMap<>();
        modules.forEach((name, current) -> sources.put(name, current.sources()));
        if (running.names().contains(module)) sources.put(module, running.module(module).sources());
        else sources.remove(module);
        return of(SourceGraph.modulesFrom(sources));
    }

    private Set<SourceFile> sources() {
        return modules.values().stream().flatMap(module -> module.sources().stream()).collect(Collectors.toSet());
    }
}
