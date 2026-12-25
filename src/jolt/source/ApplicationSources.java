package jolt.source;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The sources of each module, before their dependencies are known, and the paths of the Java files that belong to no module,
 * relative to the source root.
 */
public record ApplicationSources(Map<String, List<SourceFile>> modules, List<String> outside) {
    private static final int MOST_NAMED = 10;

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
        SourceTree tree = SourceTree.of(root);
        Map<String, List<SourceFile>> sources = new TreeMap<>();
        for (var module : tree.modules().entrySet()) {
            List<SourceFile> files = new ArrayList<>();
            for (Path path : module.getValue()) files.add(SourceFile.read(path, known));
            sources.put(module.getKey(), files);
        }
        return new ApplicationSources(sources, tree.outside().stream().map(file -> root.relativize(file).toString()).toList());
    }

    /** Fails if a Java file belongs to no module. */
    public void requireOnlyModules() {
        if (!outside.isEmpty())
            throw new SourceGraph.RootException("Java files outside of a module: " + outside.subList(0, Math.min(MOST_NAMED, outside.size()))
                    + (outside.size() > MOST_NAMED ? " and " + (outside.size() - MOST_NAMED) + " more" : "")
                    + " — the sources of a module are in <module>/" + SourceTree.MAIN);
    }

    static ApplicationSources of(ApplicationGraph graph) {
        return new ApplicationSources(graph.modules().values().stream()
                .collect(Collectors.toMap(SourceModule::name, SourceModule::sources)), List.of());
    }

    /**
     * Sources without a package or that cannot be parsed, packages that are reserved or in a library, and sources without a main package, for
     * each module that has any. They are errors of one module, unlike a package with several owners.
     */
    public Map<String, List<String>> sourceErrors(Set<String> libraryPackages) {
        Map<String, List<String>> errors = new TreeMap<>();
        modules.forEach((module, sources) -> {
            List<String> found = sourceErrorsOf(module, sources, libraryPackages);
            if (found.isEmpty()) found = mainPackageError(module, sources, libraryPackages).stream().toList();
            if (!found.isEmpty()) errors.put(module, found);
        });
        return errors;
    }

    /** The errors that need no main package. */
    static List<String> sourceErrorsOf(String module, List<SourceFile> sources, Set<String> libraryPackages) {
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
        return errors;
    }

    /** Why Jolt cannot generate a class in the main package of a module without other errors. */
    private static Optional<String> mainPackageError(String module, List<SourceFile> sources, Set<String> libraryPackages) {
        String start = "compile error [" + module + "] ";
        Set<String> declared = SourceModule.packagesOf(sources);
        if (declared.isEmpty()) return Optional.of(start + "no source of the module declares a package");
        Optional<String> main = SourceModule.mainPackageOf(sources);
        if (main.isEmpty()) return Optional.of(start + "the packages " + String.join(", ", declared)
                + " have no common start, but Jolt generates a class of the module in the package that they share");
        Optional<String> owner = ReservedPackages.reservationOf(main.get()).map(name -> "reserved for " + name)
                .or(() -> main.filter(libraryPackages::contains).map(_ -> "in a library"));
        return owner.map(reason -> start + "package " + main.get() + " is " + reason
                + ", but Jolt generates a class of the module there, because its sources share this package");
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
