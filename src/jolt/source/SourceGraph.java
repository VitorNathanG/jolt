package jolt.source;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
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
import java.util.stream.Stream;

/** Source discovery and dependency-DAG operations. */
public final class SourceGraph {
    private SourceGraph() {}

    /** The sources of each directory that has any. */
    static Map<String, List<SourceFile>> readModules(List<Path> entries, Map<Path, SourceFile> known)
            throws IOException {
        Map<String, List<SourceFile>> sources = new TreeMap<>();
        for (Path directory : entries.stream().filter(Files::isDirectory).toList()) {
            List<SourceFile> files = readSources(directory, known);
            if (!files.isEmpty()) sources.put(directory.getFileName().toString(), files);
        }
        return sources;
    }

    /** Modules with the given sources, whose imports are limited to each other. */
    static Map<String, SourceModule> connect(Map<String, List<SourceFile>> sources) {
        PackageOwners owners = new PackageOwners(sources);
        Map<String, SourceModule> modules = new TreeMap<>();
        sources.forEach((name, files) ->
                modules.put(name, new SourceModule(name, files, importsOf(name, files, sources.keySet(), owners))));
        return modules;
    }

    private static List<SourceFile> readSources(Path directory, Map<Path, SourceFile> known) throws IOException {
        List<SourceFile> sources = new ArrayList<>();
        try (Stream<Path> files = Files.walk(directory)) {
            for (Path path : files.filter(SourceFile::isSource).toList()) sources.add(SourceFile.read(path, known));
        }
        return sources;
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
            if (SourceModule.declares(source, module, sources))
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

    /** Java files are directly in the source root. */
    public static final class RootException extends RuntimeException {
        RootException(String message) { super(message); }
    }

    /** A package has more than one owner. */
    public static final class ConflictException extends RuntimeException {
        ConflictException(String message) { super(message); }
    }

    private enum Visit { ACTIVE, DONE }
}
