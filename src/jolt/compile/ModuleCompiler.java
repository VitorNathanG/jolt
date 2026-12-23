package jolt.compile;

import jolt.source.SourceFile;
import jolt.source.SourceModule;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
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
import java.util.stream.Stream;

/** Runs one isolated, in-process javac task for a source module. */
public final class ModuleCompiler {
    private final JavaCompiler compiler;
    private final Path frameworkJar;

    public ModuleCompiler(Path frameworkJar) {
        this.compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        if (compiler == null) throw new IllegalStateException("Jolt requires a JDK with an in-process compiler");
        this.frameworkJar = frameworkJar;
    }

    public CompilationResult compile(SourceModule module, Path outputDirectory,
                                     Collection<Path> dependencyOutputs) {
        List<String> structureErrors = structureErrors(module);
        if (!structureErrors.isEmpty()) return new CompilationResult(structureErrors);
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (var files = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            Files.createDirectories(outputDirectory);
            files.setLocationFromPaths(StandardLocation.CLASS_OUTPUT, List.of(outputDirectory));
            files.setLocationFromPaths(StandardLocation.ANNOTATION_PROCESSOR_PATH, List.of(frameworkJar));
            files.setLocationFromPaths(StandardLocation.MODULE_PATH,
                    Stream.concat(Stream.of(frameworkJar), dependencyOutputs.stream()).toList());
            // Without a location, javac uses the class path of this process, which contains the framework too.
            files.setLocationFromPaths(StandardLocation.CLASS_PATH, List.of());
            List<JavaFileObject> units = new ArrayList<>();
            boolean declared = module.declaration().isPresent();
            if (!declared)
                units.add(new SuppliedDeclaration(ModuleDeclarations.textFor(module.name(), dependencyOutputs)));
            module.sources().forEach(source -> units.add(new SourceText(source)));
            var options = List.of(
                    "-nowarn",
                    "-processor", "jolt.processor.JoltProcessor",
                    "-Ajolt.module=" + module.name());
            boolean successful = compiler.getTask(null, files, diagnostics, options, null, units).call();
            if (successful) {
                if (!declared) ModuleDeclarations.exportAllPackages(outputDirectory);
                return CompilationResult.success();
            }
            List<String> errors = diagnostics.getDiagnostics().stream()
                    .filter(diagnostic -> diagnostic.getKind() == Diagnostic.Kind.ERROR)
                    .map(diagnostic -> "compile error [" + module.name() + "] " + textOf(diagnostic))
                    .toList();
            // javac can fail without a diagnostic, for example after overflowing its stack.
            return new CompilationResult(errors.isEmpty()
                    ? List.of("compile error [" + module.name() + "] javac failed without reporting an error")
                    : errors);
        } catch (IOException e) {
            return new CompilationResult(List.of("compile error [" + module.name() + "] " + e));
        }
    }

    private static List<String> structureErrors(SourceModule module) {
        String prefix = "compile error [" + module.name() + "] ";
        if (!SourceModule.isPossibleName(module.name()))
            return List.of(prefix + module.name() + " cannot be the name of a module");
        return module.misplacedDeclarations().stream()
                .map(file -> prefix + file.path() + ": module-info.java must be directly in the directory of the module")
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

    /** Gives javac the text already read by the scan, under the path of its file. */
    private static final class SourceText extends SimpleJavaFileObject {
        private final SourceFile source;

        SourceText(SourceFile source) {
            super(source.path().toUri(), Kind.SOURCE);
            this.source = source;
        }

        @Override public String getName() { return source.path().toString(); }
        @Override public CharSequence getCharContent(boolean ignoreEncodingErrors) { return source.text(); }
    }

    public record CompilationResult(List<String> errors) {
        public CompilationResult { errors = List.copyOf(errors); }
        static CompilationResult success() { return new CompilationResult(List.of()); }
        public boolean successful() { return errors.isEmpty(); }
    }
}
