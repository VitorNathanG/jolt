package jolt.compile;

import jolt.model.ModuleModel;
import jolt.processor.JoltProcessor;
import jolt.processor.Wiring;
import jolt.source.SourceModule;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.FileObject;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardLocation;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

/** Runs one isolated, in-process javac task for a source module. */
public final class ModuleCompiler {
    private final JavaCompiler compiler;
    private final Path frameworkJar;
    private final Wiring wiring;

    /** Compiles modules whose objects a container creates and connects, so that a reload can replace them. */
    public static ModuleCompiler forDevelopment(Path frameworkJar) {
        return new ModuleCompiler(frameworkJar, Wiring.DEVELOPMENT);
    }

    /** Compiles modules with one method for each object, for a generated class that calls them. */
    public static ModuleCompiler forRelease(Path frameworkJar) {
        return new ModuleCompiler(frameworkJar, Wiring.RELEASE);
    }

    private ModuleCompiler(Path frameworkJar, Wiring wiring) {
        this.compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        if (compiler == null) throw new IllegalStateException("Jolt requires a JDK with an in-process compiler");
        this.frameworkJar = frameworkJar;
        this.wiring = wiring;
    }

    public CompilationResult compile(SourceModule module, Path outputDirectory,
                                     Collection<Path> dependencyOutputs) {
        List<String> structureErrors = structureErrors(module);
        if (!structureErrors.isEmpty()) return CompilationResult.failure(structureErrors);
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (var files = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            Files.createDirectories(outputDirectory);
            files.setLocationFromPaths(StandardLocation.CLASS_OUTPUT, List.of(outputDirectory));
            files.setLocationFromPaths(StandardLocation.MODULE_PATH,
                    Stream.concat(Stream.of(frameworkJar), dependencyOutputs.stream()).toList());
            // Without a location, javac uses the class path of this process, which contains the framework too.
            files.setLocationFromPaths(StandardLocation.CLASS_PATH, List.of());
            List<JavaFileObject> units = new ArrayList<>();
            boolean declared = module.declaration().isPresent();
            if (!declared)
                units.add(new SuppliedDeclaration(ModuleDeclarations.textFor(module.name(), dependencyOutputs)));
            module.sources().forEach(source -> units.add(source.toFileObject()));
            ClassRecorder recorder = new ClassRecorder(files);
            JoltProcessor processor = new JoltProcessor(module.name(), wiring);
            JavaCompiler.CompilationTask task =
                    compiler.getTask(null, recorder, diagnostics, List.of("-nowarn"), null, units);
            task.setProcessors(List.of(processor));
            if (succeeds(task)) {
                Set<String> misnamed = CompiledClasses.withoutFile(recorder.written, outputDirectory);
                if (!misnamed.isEmpty())
                    return CompilationResult.failure(misnamed.stream().map(name -> CompileErrors.in(module.name(), name
                            + " has no class file with its name, because the file system ignores case"
                            + " — packages and classes must not differ only in case")).toList());
                if (!declared) ModuleDeclarations.exportAllPackages(outputDirectory);
                return CompilationResult.success(processor.model());
            }
            List<String> errors = diagnostics.getDiagnostics().stream()
                    .filter(diagnostic -> diagnostic.getKind() == Diagnostic.Kind.ERROR)
                    .map(diagnostic -> CompileErrors.in(module.name(), textOf(diagnostic)))
                    .toList();
            // javac can fail without a diagnostic, for example after overflowing its stack.
            return CompilationResult.failure(errors.isEmpty()
                    ? List.of(CompileErrors.in(module.name(), "javac failed without reporting an error"))
                    : errors);
        } catch (IOException e) {
            return CompilationResult.failure(List.of(CompileErrors.in(module.name(), e.toString())));
        }
    }

    /** javac fails after overflowing its stack, but passes on an overflow in a processor. */
    private static boolean succeeds(JavaCompiler.CompilationTask task) {
        try {
            return task.call();
        } catch (RuntimeException e) {
            if (e.getCause() instanceof StackOverflowError) return false;
            throw e;
        }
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
    private static final class ClassRecorder extends ForwardingJavaFileManager<JavaFileManager> {
        private final Set<String> written = new TreeSet<>();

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
