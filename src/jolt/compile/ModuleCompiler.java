package jolt.compile;

import jolt.model.ModuleModel;
import jolt.source.CompilerFiles;
import jolt.source.SourceModule;
import jolt.wiring.ModuleWiring;
import jolt.wiring.Wiring;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.FileObject;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardLocation;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Stream;

/** Compiles a source module with one isolated, in-process javac task, and adds the classes that wire its objects. */
public final class ModuleCompiler {
    private final JavaCompiler compiler;
    private final Path frameworkJar;
    private final List<Path> libraries;
    private final ModuleWiring wiring;

    /** Compiles modules whose objects a container creates and connects, so that a reload can replace them. */
    public static ModuleCompiler forDevelopment(Path frameworkJar, List<Path> libraries) {
        return new ModuleCompiler(frameworkJar, libraries, Wiring.DEVELOPMENT);
    }

    /** Compiles modules with one method for each object, for a generated class that calls them. */
    public static ModuleCompiler forRelease(Path frameworkJar, List<Path> libraries) {
        return new ModuleCompiler(frameworkJar, libraries, Wiring.RELEASE);
    }

    private ModuleCompiler(Path frameworkJar, List<Path> libraries, Wiring wiring) {
        this.compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        if (compiler == null) throw new IllegalStateException("Jolt requires a JDK with an in-process compiler");
        this.frameworkJar = frameworkJar;
        this.libraries = List.copyOf(libraries);
        this.wiring = new ModuleWiring(frameworkJar, libraries, wiring);
    }

    /** The output directory must be absent or empty. */
    public CompilationResult compile(SourceModule module, Path outputDirectory,
                                     Collection<Path> dependencyOutputs) {
        return compile(module, outputDirectory, outputDirectory, dependencyOutputs);
    }

    /**
     * Writes the classes that wire the objects to a directory of their own, so that the others can be read again. Both must be
     * absent or empty.
     */
    public CompilationResult compile(SourceModule module, Path outputDirectory, Path generatedDirectory,
                                     Collection<Path> dependencyOutputs) {
        List<String> structureErrors = structureErrors(module);
        if (!structureErrors.isEmpty()) return CompilationResult.failure(structureErrors);
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (var files = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            // On a file system that ignores case, the generated classes need the directory with the spelling of their package.
            Files.createDirectories(outputDirectory.resolve(module.name()));
            files.setLocationFromPaths(StandardLocation.CLASS_OUTPUT, List.of(outputDirectory));
            files.setLocationFromPaths(StandardLocation.MODULE_PATH,
                    Stream.concat(Stream.of(frameworkJar), dependencyOutputs.stream()).toList());
            // Without a location, javac uses the class path of this process, which contains the framework too.
            files.setLocationFromPaths(StandardLocation.CLASS_PATH, libraries);
            List<JavaFileObject> units = new ArrayList<>();
            boolean declared = module.declaration().isPresent();
            if (!declared)
                units.add(new SuppliedDeclaration(ModuleDeclarations.textFor(module.name(), dependencyOutputs)));
            module.sources().forEach(source -> units.add(source.toFileObject()));
            ClassRecorder recorder = new ClassRecorder(files);
            JavaCompiler.CompilationTask task =
                    compiler.getTask(null, recorder, diagnostics, optionsFor(module.name(), dependencyOutputs), null, units);
            if (task.call()) {
                CompilationResult result = wire(module, recorder.written, outputDirectory, generatedDirectory, dependencyOutputs);
                if (!declared && result.errors().isEmpty()) ModuleDeclarations.exportAllPackages(outputDirectory);
                return result;
            }
            return CompilationResult.failure(errorsIn(diagnostics, module.name(), ModuleCompiler::textOf));
        } catch (IOException e) {
            return CompilationResult.failure(List.of(CompileErrors.in(module.name(), e.toString())));
        }
    }

    /** What a failed task reported. There is always an error. */
    static List<String> errorsIn(DiagnosticCollector<JavaFileObject> diagnostics, String module,
                                 Function<Diagnostic<? extends JavaFileObject>, String> text) {
        List<String> errors = diagnostics.getDiagnostics().stream()
                .filter(diagnostic -> diagnostic.getKind() == Diagnostic.Kind.ERROR)
                .map(diagnostic -> CompileErrors.in(module, text.apply(diagnostic)))
                .toList();
        // javac can fail without a diagnostic, for example after overflowing its stack.
        return errors.isEmpty() ? List.of(CompileErrors.in(module, "javac failed without reporting an error")) : errors;
    }

    /**
     * The objects of a module that was compiled from the same sources with the same dependencies. The directory has only the
     * classes of the compiler.
     */
    public CompilationResult read(SourceModule module, Path outputDirectory, Collection<Path> dependencyOutputs)
            throws IOException {
        return switch (wiring.read(module, CompiledClasses.byName(outputDirectory), List.copyOf(dependencyOutputs))) {
            case ModuleWiring.Result.Rejected(List<ModuleWiring.Error> errors) -> rejected(module, errors);
            case ModuleWiring.Result.Generated(ModuleModel model, var _) -> CompilationResult.success(model);
        };
    }

    private static CompilationResult rejected(SourceModule module, List<ModuleWiring.Error> errors) {
        return CompilationResult.failure(errors.stream().map(error -> CompileErrors.of(module.name(), error)).toList());
    }

    /**
     * Libraries are no modules, so every module gets the permission to read them, also one that is already compiled, because
     * its classes can name their types. A library can name types of the JDK that no module requires.
     */
    private List<String> optionsFor(String module, Collection<Path> dependencyOutputs) throws IOException {
        List<String> options = new ArrayList<>(List.of("-nowarn", "-proc:none"));
        if (libraries.isEmpty()) return options;
        options.addAll(List.of("--add-modules", String.join(",", ModuleDeclarations.JDK_MODULES)));
        options.addAll(List.of("--add-reads", module + "=ALL-UNNAMED"));
        for (Path output : dependencyOutputs)
            options.addAll(List.of("--add-reads", ModuleDeclarations.nameIn(output) + "=ALL-UNNAMED"));
        return options;
    }

    /** Reads no class before all have the file with their name, because another one could be there. */
    private CompilationResult wire(SourceModule module, Set<String> written, Path outputDirectory, Path generatedDirectory,
                                   Collection<Path> dependencyOutputs) throws IOException {
        List<String> misnamed = misnamedErrors(module, written, outputDirectory);
        if (!misnamed.isEmpty()) return CompilationResult.failure(misnamed);
        return switch (wiring.read(module, CompiledClasses.byName(outputDirectory), List.copyOf(dependencyOutputs))) {
            case ModuleWiring.Result.Rejected(List<ModuleWiring.Error> errors) -> rejected(module, errors);
            case ModuleWiring.Result.Generated(ModuleModel model, Map<String, byte[]> classes) -> {
                Files.createDirectories(generatedDirectory.resolve(module.name()));
                write(classes, generatedDirectory);
                List<String> errors = misnamedErrors(module, classes.keySet(), generatedDirectory);
                yield errors.isEmpty() ? CompilationResult.success(model) : CompilationResult.failure(errors);
            }
        };
    }

    static void write(Map<String, byte[]> classes, Path outputDirectory) throws IOException {
        for (Map.Entry<String, byte[]> generated : classes.entrySet()) {
            try {
                Files.write(CompiledClasses.fileOf(generated.getKey(), outputDirectory), generated.getValue(),
                        StandardOpenOption.CREATE_NEW);
            } catch (FileAlreadyExistsException e) {
                // A class of the module has the name in another case. The file keeps that name, so the generated class is
                // reported as one without a file.
            }
        }
    }

    static List<String> misnamedErrors(SourceModule module, Set<String> written, Path outputDirectory)
            throws IOException {
        return CompiledClasses.withoutFile(written, outputDirectory).stream()
                .map(name -> CompileErrors.in(module.name(), name
                        + " has no class file with its name, because the file system ignores case"
                        + " — packages and classes must not differ only in case"))
                .toList();
    }

    private static List<String> structureErrors(SourceModule module) {
        if (!SourceModule.isPossibleName(module.name()))
            return List.of(CompileErrors.in(module.name(), module.name() + " cannot be the name of a module"));
        return module.misplacedDeclarations().stream()
                .map(file -> CompileErrors.in(module.name(),
                        file.path() + ": module-info.java must be directly in the directory of the module"))
                .toList();
    }

    /** The user cannot open a supplied declaration, so its name and position are left out. */
    private static String textOf(Diagnostic<? extends JavaFileObject> diagnostic) {
        return diagnostic.getSource() instanceof SuppliedDeclaration ? diagnostic.getMessage(null) : diagnostic.toString();
    }

    /** The declaration of a module whose sources contain none. */
    private static final class SuppliedDeclaration extends SimpleJavaFileObject {
        private final String text;

        SuppliedDeclaration(String text) {
            super(URI.create("jolt:///module-info.java"), Kind.SOURCE);
            this.text = text;
        }

        @Override public CharSequence getCharContent(boolean ignoreEncodingErrors) { return text; }
    }

    /** Remembers the names of the classes that javac writes, also of those that it overwrites later. */
    static final class ClassRecorder extends CompilerFiles {
        final Set<String> written = new TreeSet<>();

        ClassRecorder(JavaFileManager files) { super(files); }

        @Override
        public JavaFileObject getJavaFileForOutput(Location location, String className, JavaFileObject.Kind kind,
                                                   FileObject sibling) throws IOException {
            if (kind == JavaFileObject.Kind.CLASS) written.add(className);
            return super.getJavaFileForOutput(location, className, kind, sibling);
        }
    }

    /** Has either errors or the model of the module. */
    public record CompilationResult(List<String> errors, Optional<ModuleModel> model) {
        public CompilationResult {
            errors = List.copyOf(errors);
            if (errors.isEmpty() != model.isPresent())
                throw new IllegalArgumentException("a compilation has either errors or a model");
        }
        static CompilationResult success(ModuleModel model) {
            return new CompilationResult(List.of(), Optional.of(model));
        }
        static CompilationResult failure(List<String> errors) {
            return new CompilationResult(errors, Optional.empty());
        }
    }
}
