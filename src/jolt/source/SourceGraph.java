package jolt.source;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/** Dependencies between modules, and operations on their graph. */
public final class SourceGraph {
    private SourceGraph() {}

    /** Modules with the given sources, whose imports are limited to each other. */
    static Map<String, SourceModule> connect(Map<String, List<SourceFile>> sources) {
        Map<String, String> mainPackages = new TreeMap<>();
        sources.forEach((name, files) -> mainPackages.put(name, SourceModule.mainPackageOf(files).orElseThrow(() ->
                new IllegalArgumentException("the sources of " + name + " share no package"))));
        return connect(sources, mainPackages);
    }

    /** Like the other method, for sources that do not decide the main packages of their modules. */
    static Map<String, SourceModule> connect(Map<String, List<SourceFile>> sources, Map<String, String> mainPackages) {
        PackageOwners owners = new PackageOwners(sources, mainPackages);
        Map<String, SourceModule> modules = new TreeMap<>();
        sources.forEach((name, files) -> modules.put(name,
                new SourceModule(name, mainPackages.get(name), files, importsOf(name, files, sources.keySet(), owners))));
        return modules;
    }

    private static Set<String> importsOf(String module, List<SourceFile> sources, Set<String> modules,
                                         PackageOwners owners) {
        Predicate<String> isModule = name -> modules.contains(name) && SourceModule.isPossibleName(name);
        Set<String> result = new HashSet<>();
        for (SourceFile source : sources) {
            SourceNames names = source.names();
            names.imported().forEach(name -> owners.ownerOfImport(name).ifPresent(result::add));
            names.qualified().forEach(name -> owners.ownerOfType(name).ifPresent(result::add));
            names.importedModules().stream().filter(isModule).forEach(result::add);
            if (SourceModule.declares(source, sources))
                names.requiredModules().stream().filter(isModule).forEach(result::add);
        }
        result.remove(module);
        return result;
    }

    static List<String> topologicalOrder(Map<String, SourceModule> modules) {
        Map<String, Visit> visits = new HashMap<>();
        List<String> result = new ArrayList<>();
        Deque<String> path = new ArrayDeque<>();
        for (String module : modules.keySet()) visit(module, modules, visits, result, path);
        return List.copyOf(result);
    }

    private static void visit(String name, Map<String, SourceModule> modules, Map<String, Visit> visits,
                              List<String> result, Deque<String> path) {
        Visit state = visits.get(name);
        if (state == Visit.DONE) return;
        if (state == Visit.ACTIVE) {
            List<String> cycle = new ArrayList<>(path);
            cycle = cycle.subList(cycle.indexOf(name), cycle.size());
            throw new CycleException("dependency cycle: " + String.join(" -> ", cycle) + " -> " + name);
        }
        visits.put(name, Visit.ACTIVE);
        path.addLast(name);
        for (String dependency : modules.get(name).imports())
            visit(dependency, modules, visits, result, path);
        path.removeLast();
        visits.put(name, Visit.DONE);
        result.add(name);
    }

    static Set<String> dependenciesOf(Map<String, SourceModule> modules, String module) {
        Set<String> result = new TreeSet<>();
        Deque<String> pending = new ArrayDeque<>(modules.get(module).imports());
        while (!pending.isEmpty()) {
            String dependency = pending.pop();
            if (result.add(dependency)) pending.addAll(modules.get(dependency).imports());
        }
        return result;
    }

    static Set<String> dependentsOf(Map<String, SourceModule> modules, Set<String> seeds) {
        Set<String> result = new TreeSet<>();
        boolean changed;
        do {
            changed = false;
            for (SourceModule module : modules.values()) {
                if (seeds.contains(module.name()) || result.contains(module.name())) continue;
                if (module.imports().stream().anyMatch(dep -> seeds.contains(dep) || result.contains(dep)))
                    changed |= result.add(module.name());
            }
        } while (changed);
        return result;
    }

    static String describe(Map<String, SourceModule> modules) {
        return modules.values().stream()
                .map(module -> module.name() + (module.imports().isEmpty() ? "" : " -> " + module.imports()))
                .collect(Collectors.joining(", "));
    }

    public static final class CycleException extends RuntimeException {
        CycleException(String message) { super(message); }
    }

    /** There are files that no module can have. */
    public static final class RootException extends RuntimeException {
        RootException(String message) { super(message); }
    }

    /** A package or the name of a resource file has more than one owner. */
    public static final class ConflictException extends RuntimeException {
        ConflictException(String message) { super(message); }
    }

    private enum Visit { ACTIVE, DONE }
}
