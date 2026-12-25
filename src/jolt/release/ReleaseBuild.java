package jolt.release;

import jolt.compile.CompileErrors;
import jolt.compile.Directories;
import jolt.compile.GeneratedCompiler;
import jolt.compile.ModuleCompiler;
import jolt.library.Libraries;
import jolt.library.LibraryException;
import jolt.library.LibraryFile;
import jolt.model.ModuleModel;
import jolt.model.ObjectGraph;
import jolt.model.WiringException;
import jolt.source.ApplicationGraph;
import jolt.source.ApplicationSources;
import jolt.source.ChangedFileException;
import jolt.source.ResourceFile;
import jolt.source.SourceEncodingException;
import jolt.source.SourceGraph;
import jolt.source.SourceRoot;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SequencedMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.jar.Attributes;

/** Builds one executable JAR from the sources of an application, and directories with copies of its libraries and the generated source. */
public final class ReleaseBuild {
    private static final Attributes.Name MODULE_NAME = new Attributes.Name("Automatic-Module-Name");

    /** Finds the libraries that a file lists. */
    @FunctionalInterface
    public interface LibraryReader {
        Libraries read(LibraryFile file) throws LibraryException;
    }

    private final Path frameworkJar;
    private final LibraryReader reader;
    private final Consumer<String> notes;

    /** The notes are about circumstances that do not stop a build, and about downloads. */
    public ReleaseBuild(Path frameworkJar, Consumer<String> notes) {
        this(frameworkJar, file -> Libraries.of(file, notes), notes);
    }

    ReleaseBuild(Path frameworkJar, LibraryReader reader, Consumer<String> notes) {
        this.frameworkJar = frameworkJar;
        this.reader = reader;
        this.notes = notes;
    }

    /** Replaces the target only after everything else succeeded, so its libraries are in their places before. */
    public void build(String sourceRoot, String targetFile) throws BuildException, IOException {
        Path root = existingRoot(sourceRoot);
        Path target = targetFile(Path.of(targetFile).toAbsolutePath());
        if (SourceRoot.isInResources(root, target))
            throw new BuildException(List.of("the target would be a resource file of the application: " + target));
        SourceRoot.noteAboutLinks(root).ifPresent(notes);
        Libraries libraries = librariesOf(root);
        ApplicationGraph application = read(root, libraries.packages());

        Path working = Files.createTempDirectory(Files.createDirectories(target.getParent()), ".jolt-release-");
        try {
            Path jar = working.resolve("application.jar");
            LibraryCopies copies = LibraryCopies.prepare(libraries, working, target);
            Map<String, String> sources = build(application, copies, working, jar);
            copies.publish();
            new SourceCopies(target, root, notes).publish(sources);
            Files.move(jar, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (ChangedFileException e) {
            throw new BuildException(List.of(e.getMessage()));
        } finally {
            delete(working);
        }
    }

    /** The real path of a source root. */
    public static Path existingRoot(String sourceRoot) throws BuildException, IOException {
        try {
            return SourceRoot.of(sourceRoot);
        } catch (IllegalArgumentException e) {
            throw new BuildException(List.of(e.getMessage()));
        }
    }

    private Libraries librariesOf(Path root) throws BuildException {
        try {
            return reader.read(LibraryFile.in(root));
        } catch (LibraryException e) {
            throw new BuildException(e.errors());
        }
    }

    /** Writes a JAR with the packages of the framework that a release has, against which its modules are compiled. */
    public static void writeFramework(Path frameworkJar, Path target) throws IOException {
        ReleaseJar content = new ReleaseJar();
        content.addFramework(frameworkJar);
        content.write(target, frameworkAttributes());
    }

    /** Writes a JAR with only these resource files. Fails if one changed since it was read. */
    public static void writeResources(List<ResourceFile> files, Path target) throws IOException {
        ReleaseJar content = new ReleaseJar();
        content.addResources(files);
        content.write(target, new LinkedHashMap<>());
    }

    private static SequencedMap<Attributes.Name, String> frameworkAttributes() {
        return new LinkedHashMap<>(Map.of(MODULE_NAME, "jolt"));
    }

    /** Resolves links in the directory of the target, but not the target, so that a link is replaced itself. */
    private static Path targetFile(Path target) throws BuildException, IOException {
        Path resolved = target.getParent() == null ? target
                : resolve(target.getParent()).resolve(target.getFileName()).normalize();
        if (Files.isDirectory(resolved, LinkOption.NOFOLLOW_LINKS))
            throw new BuildException(List.of("the target is a directory: " + target));
        if (resolved.toString().endsWith(".java"))
            throw new BuildException(List.of("the target has the name of a Java source: " + target));
        return resolved;
    }

    /** Resolves links also after a missing directory, because two dots can lead from it to an existing one. */
    private static Path resolve(Path directory) throws IOException {
        if (Files.exists(directory)) return directory.toRealPath();
        Path resolved = resolve(directory.getParent()).resolve(directory.getFileName()).normalize();
        return Files.exists(resolved) ? resolved.toRealPath() : resolved;
    }

    /** Reads the modules of an application, of which there must be one. */
    public static ApplicationGraph read(Path root, Set<String> libraryPackages) throws BuildException, IOException {
        try {
            ApplicationSources sources = ApplicationSources.read(root);
            sources.requireOnlyModules();
            if (sources.modules().isEmpty()) throw new BuildException(List.of(SourceRoot.withoutModules(root)));
            List<String> errors = sources.sourceErrors(libraryPackages).values().stream().flatMap(List::stream).toList();
            if (!errors.isEmpty()) throw new BuildException(errors);
            return sources.graph();
        } catch (SourceEncodingException | SourceGraph.RootException | SourceGraph.ConflictException
                 | SourceGraph.CycleException e) {
            throw new BuildException(List.of(e.getMessage()));
        }
    }

    /**
     * Compiles against a JAR with the packages of a release, so that the use of any other is an error in the source, and
     * against the copies of the libraries that the release gets. Returns the generated sources by the binary names of their classes.
     */
    private Map<String, String> build(ApplicationGraph application, LibraryCopies copies, Path working, Path jar)
            throws BuildException, IOException {
        Map<String, String> sources = new TreeMap<>();
        ReleaseJar content = new ReleaseJar();
        content.addFramework(frameworkJar);
        Path framework = working.resolve("framework.jar");
        content.write(framework, frameworkAttributes());

        Map<String, Path> outputs = new HashMap<>();
        List<ModuleModel> models =
                compile(application, ModuleCompiler.forRelease(framework, copies.files()), working, outputs);
        for (Path output : outputs.values()) content.addModule(output);
        application.resources().values().forEach(content::addResources);
        Map<String, String> main = ApplicationSource.generate(models, resolve(models));
        Path mainOutput = working.resolve("main");
        List<String> errors = new GeneratedCompiler(framework, copies.files()).compile("release", main, mainOutput, outputs.values());
        if (!errors.isEmpty()) throw new BuildException(errors);
        content.addModule(mainOutput);
        sources.putAll(main);
        for (Path output : outputs.values()) sources.putAll(GeneratedCompiler.read(ModuleCompiler.sourceIn(output)));
        SequencedMap<Attributes.Name, String> attributes = new LinkedHashMap<>();
        attributes.put(Attributes.Name.MAIN_CLASS, ApplicationSource.NAME);
        copies.classPath().ifPresent(classPath -> attributes.put(Attributes.Name.CLASS_PATH, classPath));
        content.write(jar, attributes);
        return sources;
    }

    /**
     * Compiles the modules in their order, except those that depend on one with errors. The place in the order names
     * each output, because the names of two modules can be equal for the file system.
     */
    private static List<ModuleModel> compile(ApplicationGraph application, ModuleCompiler compiler, Path working,
                                             Map<String, Path> outputs) throws BuildException {
        List<ModuleModel> models = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        List<String> order = application.order();
        for (int index = 0; index < order.size(); index++) {
            String module = order.get(index);
            Set<String> dependencies = application.dependenciesOf(module);
            if (!outputs.keySet().containsAll(dependencies)) continue;
            Path output = working.resolve("module-" + index);
            ModuleCompiler.CompilationResult result = compiler.compile(application.module(module), output,
                    dependencies.stream().map(outputs::get).toList());
            errors.addAll(result.errors());
            result.model().ifPresent(model -> {
                models.add(model);
                outputs.put(module, output);
            });
        }
        if (!errors.isEmpty()) throw new BuildException(errors);
        return models;
    }

    private static ObjectGraph resolve(List<ModuleModel> models) throws BuildException {
        try {
            return new ObjectGraph(models);
        } catch (WiringException e) {
            throw new BuildException(e.errors().stream().map(CompileErrors::of).toList());
        }
    }

    private void delete(Path working) {
        try {
            Directories.delete(working);
        } catch (IOException e) {
            notes.accept("cannot delete " + working + ": " + e);
        }
    }
}
