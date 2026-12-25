package jolt.source;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The content of a directory with tests, whose subdirectories have the names of modules.
 *
 * @param modules the sources by the name of their module
 * @param caseFiles the JSON files
 * @param settings the file with the settings for tests
 * @param errors files that have no meaning, which must not be ignored
 */
public record TestSources(Path root, Map<String, List<SourceFile>> modules, Map<Path, byte[]> caseFiles,
                          Optional<byte[]> settings, List<String> errors) {
    public static final String SETTINGS = "application.properties";
    private static final String CASES = ".json";
    private static final String LINK = ": links to directories are not followed";

    public TestSources {
        modules = Collections.unmodifiableMap(new TreeMap<>(modules));
        caseFiles = Collections.unmodifiableMap(new TreeMap<>(caseFiles));
        errors = List.copyOf(errors);
    }

    /** Reads each file once. Hidden files are ignored. */
    public static TestSources read(Path root, Set<String> modules) throws IOException {
        Map<String, List<SourceFile>> sources = new TreeMap<>();
        Map<Path, byte[]> caseFiles = new TreeMap<>();
        Optional<byte[]> settings = Optional.empty();
        List<String> errors = new ArrayList<>();
        for (Path entry : visibleIn(root)) {
            String name = entry.getFileName().toString();
            if (isLinkToDirectory(entry)) errors.add(entry + LINK);
            else if (Files.isDirectory(entry)) {
                if (modules.contains(name)) sources.put(name, readModule(entry, caseFiles, errors));
                else errors.add(entry + ": there is no module " + name);
            } else if (name.equals(SETTINGS)) settings = Optional.of(Files.readAllBytes(entry));
            else errors.add(entry + ": only " + SETTINGS + " and directories with the names of modules can be here");
        }
        return new TestSources(root, sources, caseFiles, settings, errors);
    }

    /** A link can lead back to a directory around it. */
    private static boolean isLinkToDirectory(Path entry) { return Files.isSymbolicLink(entry) && Files.isDirectory(entry); }

    private static List<Path> visibleIn(Path directory) throws IOException {
        try (Stream<Path> entries = Files.list(directory)) {
            return entries.filter(entry -> !entry.getFileName().toString().startsWith(".")).sorted().toList();
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    private static List<SourceFile> readModule(Path directory, Map<Path, byte[]> caseFiles, List<String> errors)
            throws IOException {
        List<SourceFile> sources = new ArrayList<>();
        for (Path entry : visibleIn(directory)) {
            if (isLinkToDirectory(entry)) errors.add(entry + LINK);
            else if (Files.isDirectory(entry)) sources.addAll(readModule(entry, caseFiles, errors));
            else if (entry.endsWith("module-info.java")) errors.add(entry + ": tests belong to the module that they test");
            else if (SourceFile.isSource(entry)) sources.add(SourceFile.read(entry, Map.of()));
            else if (entry.toString().endsWith(CASES)) caseFiles.put(entry, Files.readAllBytes(entry));
            else errors.add(entry + ": only Java sources and JSON files that tests name can be here");
        }
        return sources;
    }

    /**
     * Errors by the module of the tests: a package that cannot be read or is reserved, or one that belongs to another module
     * or to its tests.
     */
    public Map<String, List<String>> packageErrors(ApplicationGraph application, Set<String> libraryPackages) {
        Map<String, List<String>> errors = new TreeMap<>();
        new ApplicationSources(modules, List.of()).sourceErrors(libraryPackages)
                .forEach((module, found) -> errors.computeIfAbsent(module, _ -> new ArrayList<>()).addAll(found));
        Map<String, String> owners = new TreeMap<>();
        for (SourceModule module : application.modules().values()) {
            owners.put(module.name(), module.name());
            for (SourceFile source : module.sources())
                source.names().declaredPackage().ifPresent(name -> owners.put(name, module.name()));
        }
        modules.forEach((module, sources) -> {
            for (SourceFile source : sources)
                source.names().declaredPackage().ifPresent(name -> {
                    String owner = owners.putIfAbsent(name, module);
                    if (owner != null && !owner.equals(module))
                        errors.computeIfAbsent(module, _ -> new ArrayList<>())
                                .add("compile error [" + module + "] " + source.path() + ": the package " + name
                                        + " belongs to the module " + owner);
                });
        });
        return errors;
    }

    /** The packages that the sources declare. */
    public Set<String> packages() {
        return modules.values().stream().flatMap(List::stream).flatMap(source -> source.names().declaredPackage().stream())
                .collect(Collectors.toSet());
    }

    /** The tests of one module, with the other modules that they or the module itself can use directly. */
    public SourceModule testsOf(String module, ApplicationGraph application) {
        Map<String, List<SourceFile>> sources = new TreeMap<>();
        application.modules().forEach((name, found) -> sources.put(name, found.sources()));
        sources.merge(module, modules.get(module), (own, tests) -> Stream.concat(own.stream(), tests.stream()).toList());
        Set<String> imports = new TreeSet<>(SourceGraph.connect(sources).get(module).imports());
        imports.addAll(application.module(module).imports());
        return new SourceModule(module, modules.get(module), imports);
    }

    /** The other modules that the tests of a module can use, directly or not. */
    public static Set<String> dependenciesOf(SourceModule tests, ApplicationGraph application) {
        Set<String> dependencies = new TreeSet<>(tests.imports());
        tests.imports().forEach(module -> dependencies.addAll(application.dependenciesOf(module)));
        dependencies.addAll(application.dependenciesOf(tests.name()));
        dependencies.remove(tests.name());
        return dependencies;
    }

    /** The name of a file with cases on the class path of a test process. */
    public String resourceOf(Path caseFile) { return root.relativize(caseFile).toString(); }
}
