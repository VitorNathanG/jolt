package jolt.source;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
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
 * The tests of an application, which are in {@code src/test} of each module, and what they need.
 *
 * @param modules the sources by the name of their module, for each that has a file there
 * @param caseFiles the JSON files
 * @param settings the file with the settings for tests
 * @param errors files that have no meaning, which must not be ignored
 */
public record TestSources(Path root, Map<String, List<SourceFile>> modules, Map<Path, byte[]> caseFiles,
                          Optional<byte[]> settings, List<String> errors) {
    public static final String SETTINGS = "application-test.properties";
    private static final Path RESOURCES = Path.of("src", "test", "resources");
    private static final String CASES = ".json";

    public TestSources {
        modules = Collections.unmodifiableMap(new TreeMap<>(modules));
        caseFiles = Collections.unmodifiableMap(new TreeMap<>(caseFiles));
        errors = List.copyOf(errors);
    }

    /** Reads each file once. Hidden files are ignored. Gets the names of the modules that have sources. */
    public static TestSources read(Path root, Set<String> modules) throws IOException {
        Map<String, List<SourceFile>> sources = new TreeMap<>();
        Map<Path, byte[]> caseFiles = new TreeMap<>();
        List<String> errors = new ArrayList<>();
        for (Path module : visibleIn(root)) {
            // Links in place of modules are noted with the sources.
            if (!Files.isDirectory(module) || isLinkToDirectory(module)) continue;
            Optional<Path> directory = directoryIn(module, "src", errors);
            if (directory.isPresent()) directory = directoryIn(directory.get(), "test", errors);
            if (directory.isEmpty()) continue;
            String name = module.getFileName().toString();
            List<Path> files = new ArrayList<>();
            List<SourceFile> own = new ArrayList<>();
            for (Path entry : visibleIn(directory.get())) {
                String kind = entry.getFileName().toString();
                if (!kind.equals("java") && !kind.equals("resources") || !Files.isDirectory(entry))
                    errors.add(entry + ": only the directories java and resources can be here");
                else collect(entry, files, errors);
            }
            for (Path file : files) {
                if (file.startsWith(module.resolve(RESOURCES))) {
                    if (file.toString().endsWith(CASES)) caseFiles.put(file, Files.readAllBytes(file));
                    else errors.add(file + ": only JSON files that tests name can be here");
                } else if (file.endsWith("module-info.java")) errors.add(file + ": tests belong to the module that they test");
                else if (SourceFile.isSource(file)) own.add(SourceFile.read(file, Map.of()));
                else errors.add(file + ": only Java sources can be here; files that tests name are in " + RESOURCES);
            }
            if (files.isEmpty()) continue;
            if (modules.contains(name)) sources.put(name, own);
            else errors.add(directory.get() + ": there is no module " + name + ", because it has no sources in " + SourceTree.MAIN);
        }
        Path settings = root.resolve(SETTINGS);
        if (!Files.isRegularFile(settings) && Files.exists(settings, LinkOption.NOFOLLOW_LINKS)) errors.add(settings + ": this must be a file");
        return new TestSources(root, sources, caseFiles,
                Files.isRegularFile(settings) ? Optional.of(Files.readAllBytes(settings)) : Optional.empty(), errors);
    }

    /** Compares the names in the directory, because a file system can ignore case. */
    private static Optional<Path> directoryIn(Path parent, String name, List<String> errors) throws IOException {
        Optional<Path> found = visibleIn(parent).stream().filter(entry -> entry.getFileName().toString().equals(name)).findFirst();
        if (found.filter(TestSources::isLinkToDirectory).isPresent()) errors.add(linkError(found.get()));
        else if (name.equals("test") && found.isPresent() && !Files.isDirectory(found.get()))
            errors.add(found.get() + ": this must be a directory");
        return found.filter(entry -> Files.isDirectory(entry) && !isLinkToDirectory(entry));
    }

    /** A link can lead back to a directory around it. */
    private static boolean isLinkToDirectory(Path entry) { return Files.isSymbolicLink(entry) && Files.isDirectory(entry); }

    private static String linkError(Path link) { return link + ": links to directories are not followed"; }

    private static List<Path> visibleIn(Path directory) throws IOException {
        try (Stream<Path> entries = Files.list(directory)) {
            return entries.filter(entry -> !SourceTree.isLeftOut(entry)).sorted().toList();
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    private static void collect(Path directory, List<Path> files, List<String> errors) throws IOException {
        if (isLinkToDirectory(directory)) {
            errors.add(linkError(directory));
            return;
        }
        for (Path entry : visibleIn(directory))
            if (Files.isDirectory(entry)) collect(entry, files, errors);
            else files.add(entry);
    }

    /**
     * Errors by the module of the tests: a package that cannot be read or is reserved, or one that belongs to another module
     * or to its tests.
     */
    public Map<String, List<String>> packageErrors(ApplicationGraph application, Set<String> libraryPackages) {
        Map<String, List<String>> errors = new TreeMap<>();
        modules.forEach((module, sources) -> {
            List<String> found = ApplicationSources.sourceErrorsOf(module, sources, libraryPackages);
            if (!found.isEmpty()) errors.put(module, found);
        });
        Map<String, String> owners = new TreeMap<>();
        for (SourceModule module : application.modules().values()) {
            owners.put(module.mainPackage(), module.name());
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
        Map<String, String> mainPackages = new TreeMap<>();
        application.modules().forEach((name, found) -> {
            sources.put(name, found.sources());
            mainPackages.put(name, found.mainPackage());
        });
        sources.merge(module, modules.get(module), (own, tests) -> Stream.concat(own.stream(), tests.stream()).toList());
        Set<String> imports = new TreeSet<>(SourceGraph.connect(sources, mainPackages).get(module).imports());
        imports.addAll(application.module(module).imports());
        return new SourceModule(module, mainPackages.get(module), modules.get(module), imports);
    }

    /** The other modules that the tests of a module can use, directly or not. */
    public static Set<String> dependenciesOf(SourceModule tests, ApplicationGraph application) {
        Set<String> dependencies = new TreeSet<>(tests.imports());
        tests.imports().forEach(module -> dependencies.addAll(application.dependenciesOf(module)));
        dependencies.addAll(application.dependenciesOf(tests.name()));
        dependencies.remove(tests.name());
        return dependencies;
    }

    /** The files with cases of a module, with their names on the class path of a test process. */
    public Map<Path, String> caseFilesOf(String module) {
        Path resources = root.resolve(module).resolve(RESOURCES);
        return caseFiles.keySet().stream().filter(file -> file.startsWith(resources))
                .collect(Collectors.toMap(file -> file, file -> resources.relativize(file).toString()));
    }
}
