package jolt.source;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Source discovery and dependency-DAG operations. */
public final class SourceGraph {
    private static final String NAME = "\\p{javaJavaIdentifierStart}\\p{javaJavaIdentifierPart}*";

    private static final Pattern IMPORT = Pattern.compile("^\\s*import\\s+"
            + "(?:(?:static\\s+)?(?<package>" + NAME + ")\\.|module\\s+(?<module>" + NAME + ")\\s*;)");

    /**
     * Comments, text blocks, strings and character literals, which can contain text that looks like a directive. The
     * possessive quantifiers keep the use of the stack independent of the length of the text.
     */
    private static final Pattern NOT_CODE = Pattern.compile("//[^\\r\\n]*|/\\*(?s:.*?)\\*/"
            + "|\"\"\"(?:[^\\\\\"]|\\\\(?s:.)|\"(?!\"\"))*+\"\"\""
            + "|\"(?:[^\\\\\"\\r\\n]|\\\\.)*+\"|'(?:[^\\\\'\\r\\n]|\\\\.)*+'");

    private static final Pattern REQUIRES = Pattern.compile(
            "\\brequires\\s+(?:(?:transitive|static)\\s+)*(?<module>" + NAME + ")\\s*;");

    private SourceGraph() {}

    static Map<String, SourceModule> scan(Path root) throws IOException {
        Map<String, List<SourceFile>> sources = new TreeMap<>();
        try (Stream<Path> directories = Files.list(root)) {
            for (Path directory : directories.filter(Files::isDirectory).toList()) {
                List<SourceFile> files = readSources(directory);
                if (!files.isEmpty()) sources.put(directory.getFileName().toString(), files);
            }
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
        return modulesFrom(sources);
    }

    /** Modules with the given sources, whose imports are limited to each other. */
    static Map<String, SourceModule> modulesFrom(Map<String, List<SourceFile>> sources) {
        Map<String, SourceModule> modules = new TreeMap<>();
        sources.forEach((name, files) ->
                modules.put(name, new SourceModule(name, files, importsOf(name, files, sources.keySet()))));
        return modules;
    }

    private static List<SourceFile> readSources(Path directory) throws IOException {
        List<SourceFile> sources = new ArrayList<>();
        try (Stream<Path> files = Files.walk(directory)) {
            for (Path path : files.filter(SourceFile::isSource).toList()) sources.add(SourceFile.read(path));
        }
        return sources;
    }

    private static Set<String> importsOf(String module, List<SourceFile> sources, Set<String> modules) {
        Stream<String> imported = sources.stream()
                .flatMap(source -> source.text().lines())
                .map(IMPORT::matcher)
                .filter(Matcher::find)
                .map(match -> match.group("module") == null ? match.group("package") : match.group("module"));
        Stream<String> required = sources.stream()
                .filter(source -> SourceModule.declares(source, module, sources))
                .flatMap(source -> requirementsOf(source.text()));
        return Stream.concat(imported, required)
                .filter(name -> modules.contains(name) && !name.equals(module) && SourceModule.isPossibleName(name))
                .collect(Collectors.toSet());
    }

    private static Stream<String> requirementsOf(String declaration) {
        return REQUIRES.matcher(NOT_CODE.matcher(declaration).replaceAll(" ")).results()
                .map(match -> match.group("module"));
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
        Set<String> result = new LinkedHashSet<>();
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

    private enum Visit { ACTIVE, DONE }
}
