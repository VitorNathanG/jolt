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
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The sources and resource files of each module, before their dependencies are known, and the files that no module can have. A module
 * without resource files is not among those with any.
 */
public record ApplicationSources(Map<String, List<SourceFile>> modules, Map<String, List<ResourceFile>> resources,
                                 List<MisplacedFile> outside) {
    private static final Pattern RESERVED = Pattern.compile("(?i).*\\.class|META-INF/(MANIFEST\\.MF|[^/]*\\.(SF|RSA|DSA|EC))");
    private static final int MOST_NAMED = 10;

    public ApplicationSources {
        modules = Collections.unmodifiableMap(new TreeMap<>(modules));
        resources = Collections.unmodifiableMap(new TreeMap<>(resources));
        outside = outside.stream().sorted(Comparator.comparing(MisplacedFile::path)).toList();
    }

    public static ApplicationSources none() { return new ApplicationSources(Map.of(), Map.of(), List.of()); }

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
        List<MisplacedFile> outside = new ArrayList<>();
        tree.outside().forEach(file -> outside.add(misplaced(root, file, MisplacedFile.Reason.JAVA)));
        tree.withoutModule().forEach(file -> outside.add(misplaced(root, file, MisplacedFile.Reason.NO_MODULE)));
        return new ApplicationSources(sources, readResources(root, tree, outside), outside);
    }

    private Map<String, List<ResourceFile>> readResources(Path root, SourceTree tree, List<MisplacedFile> outside) throws IOException {
        Map<Path, ResourceFile> known = resources.values().stream().flatMap(List::stream)
                .collect(Collectors.toMap(ResourceFile::path, file -> file));
        Map<String, List<ResourceFile>> found = new TreeMap<>();
        for (var module : tree.resources().entrySet()) {
            List<ResourceFile> files = new ArrayList<>();
            for (Path path : module.getValue()) {
                String name = nameOf(root, path);
                Optional<MisplacedFile.Reason> reason = reasonAgainst(name, tree.modules().containsKey(module.getKey()));
                if (reason.isPresent()) outside.add(misplaced(root, path, reason.get()));
                else files.add(ResourceFile.read(name, path, known));
            }
            if (!files.isEmpty()) found.put(module.getKey(), files.stream().sorted(Comparator.comparing(ResourceFile::name)).toList());
        }
        return found;
    }

    /** The URI can represent more characters than a path, whose text depends on the locale. */
    private static String nameOf(Path root, Path file) {
        int length = root.relativize(file).getNameCount() - 1 - SourceTree.RESOURCES.getNameCount();
        List<String> parts = List.of(file.toUri().getPath().split("/"));
        return String.join("/", parts.subList(parts.size() - length, parts.size()));
    }

    private static Optional<MisplacedFile.Reason> reasonAgainst(String name, boolean hasModule) {
        if (!hasModule) return Optional.of(MisplacedFile.Reason.NO_MODULE);
        if (RESERVED.matcher(name).matches()) return Optional.of(MisplacedFile.Reason.RESERVED);
        return name.indexOf('\uFFFD') >= 0 ? Optional.of(MisplacedFile.Reason.UNREADABLE_NAME) : Optional.empty();
    }

    private static MisplacedFile misplaced(Path root, Path file, MisplacedFile.Reason reason) {
        return new MisplacedFile(root.relativize(file).toString(), reason);
    }

    /** Fails if there is a file that no module can have. Names those with the first reason. */
    public void requireOnlyModules() {
        if (outside.isEmpty()) return;
        MisplacedFile.Reason reason = outside.stream().map(MisplacedFile::reason).min(Comparator.naturalOrder()).orElseThrow();
        List<String> files = outside.stream().filter(file -> file.reason() == reason).map(MisplacedFile::path).toList();
        throw new SourceGraph.RootException(reason.description() + ": " + files.subList(0, Math.min(MOST_NAMED, files.size()))
                + (files.size() > MOST_NAMED ? " and " + (files.size() - MOST_NAMED) + " more" : "") + " — " + reason.explanation());
    }

    static ApplicationSources of(ApplicationGraph graph) {
        return new ApplicationSources(graph.modules().values().stream()
                .collect(Collectors.toMap(SourceModule::name, SourceModule::sources)), graph.resources(), List.of());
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

    /** These files, but with the running ones of some modules, or without those that are not running. */
    public ApplicationSources withoutEditsTo(Set<String> held, ApplicationGraph running) {
        Map<String, List<SourceFile>> result = new TreeMap<>(modules);
        for (String module : held) {
            if (running.names().contains(module)) result.put(module, running.module(module).sources());
            else result.remove(module);
        }
        Map<String, List<ResourceFile>> files = new TreeMap<>(resources);
        for (String module : held) {
            files.remove(module);
            if (!running.resourcesOf(module).isEmpty()) files.put(module, running.resourcesOf(module));
        }
        return new ApplicationSources(result, files, outside);
    }

    /** The files that were added, removed or edited from one state to the other. */
    public Set<Path> filesChangedFrom(ApplicationGraph running) {
        ApplicationSources before = of(running);
        return Stream.concat(changedPaths(before.modules, modules, SourceFile::path), changedPaths(before.resources, resources, ResourceFile::path))
                .collect(Collectors.toSet());
    }

    private static <T> Stream<Path> changedPaths(Map<String, List<T>> before, Map<String, List<T>> after, Function<T, Path> path) {
        Set<T> old = before.values().stream().flatMap(List::stream).collect(Collectors.toSet());
        Set<T> present = after.values().stream().flatMap(List::stream).collect(Collectors.toSet());
        return Stream.concat(old.stream().filter(file -> !present.contains(file)), present.stream().filter(file -> !old.contains(file))).map(path);
    }

    /** Finds the dependencies. Fails if a package or the name of a resource file has several owners, or else if there is a dependency cycle. */
    public ApplicationGraph graph() {
        Map<String, SourceModule> connected = SourceGraph.connect(modules);
        requireDifferentNames();
        return new ApplicationGraph(connected, SourceGraph.topologicalOrder(connected), resources);
    }

    /** A release has one file with each name. */
    private void requireDifferentNames() {
        Map<String, ResourceFile> owners = new TreeMap<>();
        for (List<ResourceFile> files : resources.values())
            for (ResourceFile file : files) {
                ResourceFile other = owners.putIfAbsent(file.name(), file);
                if (other != null) throw new SourceGraph.ConflictException("resource file " + file.name() + " is in more than one module: "
                        + other.path() + ", " + file.path());
            }
    }
}
