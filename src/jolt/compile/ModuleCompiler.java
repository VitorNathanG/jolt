package jolt.compile;

import jolt.source.SourceFile;
import jolt.source.SourceModule;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.stream.Collectors;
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
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        String classpath = Stream.concat(Stream.of(frameworkJar), dependencyOutputs.stream())
                .map(Path::toString)
                .collect(Collectors.joining(File.pathSeparator));
        try (var files = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            Files.createDirectories(outputDirectory);
            var units = module.sources().stream().map(SourceText::new).toList();
            var options = List.of(
                    "-cp", classpath,
                    "-d", outputDirectory.toString(),
                    "-nowarn",
                    "-processor", "jolt.processor.JoltProcessor",
                    "-Ajolt.module=" + module.name());
            boolean successful = compiler.getTask(null, files, diagnostics, options, null, units).call();
            if (successful) return CompilationResult.success();
            List<String> errors = diagnostics.getDiagnostics().stream()
                    .filter(diagnostic -> diagnostic.getKind() == Diagnostic.Kind.ERROR)
                    .map(diagnostic -> "compile error [" + module.name() + "] " + diagnostic)
                    .toList();
            // javac can fail without a diagnostic, for example after overflowing its stack.
            return new CompilationResult(errors.isEmpty()
                    ? List.of("compile error [" + module.name() + "] javac failed without reporting an error")
                    : errors);
        } catch (IOException e) {
            return new CompilationResult(List.of("compile error [" + module.name() + "] " + e));
        }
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
