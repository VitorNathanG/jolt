package jolt.release;

import jolt.compile.CompileErrors;
import jolt.compile.Directories;
import jolt.compile.ModuleCompiler;
import jolt.model.ModuleModel;
import jolt.model.ObjectGraph;
import jolt.model.WiringException;
import jolt.source.ApplicationGraph;
import jolt.source.ApplicationSources;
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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.jar.Attributes;

/** Builds one executable JAR from the sources of an application. */
public final class ReleaseBuild {
    private static final Attributes.Name MODULE_NAME = new Attributes.Name("Automatic-Module-Name");

    private final Path frameworkJar;
    private final Consumer<String> notes;

    /** The notes are about circumstances that do not stop a build. */
    public ReleaseBuild(Path frameworkJar, Consumer<String> notes) {
        this.frameworkJar = frameworkJar;
        this.notes = notes;
    }

    /** Replaces the target only after everything else succeeded. */
    public void build(String sourceRoot, String targetFile) throws BuildException, IOException {
        Path root = existingRoot(sourceRoot);
        Path target = targetOutside(root, Path.of(targetFile).toAbsolutePath());
        SourceRoot.noteAboutLinks(root).ifPresent(notes);
        ApplicationGraph application = read(root);

        Path working = Files.createTempDirectory(Files.createDirectories(target.getParent()), ".jolt-release-");
        try {
            Path jar = working.resolve("application.jar");
            build(application, working, jar);
            Files.move(jar, target, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            delete(working);
        }
    }

    private static Path existingRoot(String sourceRoot) throws BuildException, IOException {
        try {
            return SourceRoot.of(sourceRoot);
        } catch (IllegalArgumentException e) {
            throw new BuildException(List.of(e.getMessage()));
        }
    }

    /**
     * Resolves links in the directory of the target, but not the target, so that a link is replaced itself. The compiler
     * writes sources beside the target, which would be read as those of a module if they were in the source root.
     */
    private static Path targetOutside(Path root, Path target) throws BuildException, IOException {
        Path resolved = target.getParent() == null ? target
                : resolve(target.getParent()).resolve(target.getFileName()).normalize();
        if (Files.isDirectory(resolved, LinkOption.NOFOLLOW_LINKS))
            throw new BuildException(List.of("the target is a directory: " + target));
        if (isBelow(root, resolved))
            throw new BuildException(List.of("the target must not be in the source root: " + target));
        return resolved;
    }

    /** Compares directories, because on macOS one can have several paths without a link. */
    private static boolean isBelow(Path root, Path file) throws IOException {
        for (Path directory = file.getParent(); directory != null; directory = directory.getParent())
            if (Files.exists(directory) && Files.isSameFile(directory, root)) return true;
        return false;
    }

    /** Resolves links also after a missing directory, because two dots can lead from it to an existing one. */
    private static Path resolve(Path directory) throws IOException {
        if (Files.exists(directory)) return directory.toRealPath();
        Path resolved = resolve(directory.getParent()).resolve(directory.getFileName()).normalize();
        return Files.exists(resolved) ? resolved.toRealPath() : resolved;
    }

    private static ApplicationGraph read(Path root) throws BuildException, IOException {
        try {
            ApplicationSources sources = ApplicationSources.read(root);
            sources.requireOnlyModules();
            if (sources.modules().isEmpty()) throw new BuildException(List.of(SourceRoot.withoutModules(root)));
            List<String> errors = sources.sourceErrors().values().stream().flatMap(List::stream).toList();
            if (!errors.isEmpty()) throw new BuildException(errors);
            return sources.graph();
        } catch (SourceEncodingException | SourceGraph.RootException | SourceGraph.ConflictException
                 | SourceGraph.CycleException e) {
            throw new BuildException(List.of(e.getMessage()));
        }
    }

    /** Compiles against a JAR with the packages of a release, so that the use of any other is an error in the source. */
    private void build(ApplicationGraph application, Path working, Path jar) throws BuildException, IOException {
        ReleaseJar content = new ReleaseJar();
        content.addFramework(frameworkJar);
        Path framework = working.resolve("framework.jar");
        content.write(framework, MODULE_NAME, "jolt");

        Map<String, Path> outputs = new HashMap<>();
        List<ModuleModel> models = compile(application, ModuleCompiler.forRelease(framework), working, outputs);
        for (Path output : outputs.values()) content.addModule(output);
        content.addClass(ApplicationClass.NAME, ApplicationClass.generate(models, resolve(models)));
        content.write(jar, Attributes.Name.MAIN_CLASS, ApplicationClass.NAME);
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
