package jolt.source;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The sources of each module, before their dependencies are known, and the names of the Java files in the source root,
 * which belong to no module.
 */
public record ApplicationSources(Map<String, List<SourceFile>> modules, List<String> outside) {
    public ApplicationSources {
        modules = Collections.unmodifiableMap(new TreeMap<>(modules));
        outside = outside.stream().sorted().toList();
    }

    public static ApplicationSources none() { return new ApplicationSources(Map.of(), List.of()); }

    public static ApplicationSources read(Path root) throws IOException { return none().readAgain(root); }

    /** Takes over the files that did not change. Does not read the content of files outside of a module. */
    public ApplicationSources readAgain(Path root) throws IOException {
        Map<Path, SourceFile> known = modules.values().stream().flatMap(List::stream)
                .collect(Collectors.toMap(SourceFile::path, source -> source));
        try (Stream<Path> listing = Files.list(root)) {
            List<Path> entries = listing.toList();
            return new ApplicationSources(SourceGraph.readModules(entries, known), entries.stream()
                    .filter(SourceFile::isSource)
                    .map(entry -> entry.getFileName().toString())
                    .toList());
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    /** Fails if a Java file belongs to no module. */
    public void requireOnlyModules() {
        if (!outside.isEmpty())
            throw new SourceGraph.RootException("Java files outside of a module: " + outside
                    + " — each module is a directory in the source root");
    }

    static ApplicationSources of(ApplicationGraph graph) {
        return new ApplicationSources(graph.modules().values().stream()
                .collect(Collectors.toMap(SourceModule::name, SourceModule::sources)), List.of());
    }

    /**
     * Sources without a package or that cannot be parsed, and packages that are reserved or in a library, for each module
     * that has any. They are errors of one module, unlike a package with several owners.
     */
    public Map<String, List<String>> sourceErrors(Set<String> libraryPackages) {
        Map<String, List<String>> errors = new TreeMap<>();
        modules.forEach((module, sources) -> {
            List<String> found = sourceErrorsOf(module, sources, libraryPackages);
            if (!found.isEmpty()) errors.put(module, found);
        });
        return errors;
    }

    private static List<String> sourceErrorsOf(String module, List<SourceFile> sources,
                                               Set<String> libraryPackages) {
        List<String> errors = new ArrayList<>();
        Map<String, SourceFile> declaring = new TreeMap<>();
        for (SourceFile source : sources.stream().sorted(Comparator.comparing(SourceFile::path)).toList()) {
            source.names().declaredPackage().ifPresent(name -> declaring.putIfAbsent(name, source));
            source.names().error().ifPresent(error -> errors.add("compile error [" + module + "] " + error));
        }
        declaring.forEach((name, source) -> ReservedPackages.reservationOf(name).ifPresent(owner ->
                errors.add("compile error [" + module + "] " + source.path() + ": package " + name + " is reserved for "
                        + owner)));
        declaring.forEach((name, source) -> {
            if (libraryPackages.contains(name))
                errors.add("compile error [" + module + "] " + source.path() + ": package " + name + " is in a library");
        });
        if (libraryPackages.contains(module) && !declaring.containsKey(module))
            errors.add("compile error [" + module + "] package " + module
                    + " is in a library, but Jolt generates a class of the module there");
        return errors;
    }

    /** These sources, but with the running ones of some modules, or without those that are not running. */
    public ApplicationSources withoutEditsTo(Set<String> held, ApplicationGraph running) {
        Map<String, List<SourceFile>> result = new TreeMap<>(modules);
        for (String module : held) {
            if (running.names().contains(module)) result.put(module, running.module(module).sources());
            else result.remove(module);
        }
        return new ApplicationSources(result, outside);
    }

    /** The files that were added, removed or edited from one state to the other. */
    public Set<Path> filesChangedFrom(ApplicationGraph running) {
        Set<SourceFile> before = of(running).files();
        Set<SourceFile> after = files();
        return Stream.concat(
                        before.stream().filter(source -> !after.contains(source)),
                        after.stream().filter(source -> !before.contains(source)))
                .map(SourceFile::path)
                .collect(Collectors.toSet());
    }

    private Set<SourceFile> files() {
        return modules.values().stream().flatMap(List::stream).collect(Collectors.toSet());
    }

    /** Finds the dependencies. Fails if a package has several owners, or else if there is a dependency cycle. */
    public ApplicationGraph graph() {
        Map<String, SourceModule> connected = SourceGraph.connect(modules);
        return new ApplicationGraph(connected, SourceGraph.topologicalOrder(connected));
    }
}
