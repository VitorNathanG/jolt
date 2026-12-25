package jolt.compile;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;
import jolt.source.CompilerFiles;
import jolt.source.SourceFile;
import jolt.source.SourceModule;

/** Compiles the tests of a module as an addition to it, and the sources that are generated to run them. */
public final class TestCompiler {
    private final JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
    private final Path frameworkJar;
    private final List<Path> libraries;

    /** The JAR has the types for tests. */
    public TestCompiler(Path frameworkJar, List<Path> libraries) {
        this.frameworkJar = frameworkJar;
        this.libraries = List.copyOf(libraries);
    }

    /**
     * Returns the errors. The tests can use classes of their module that it does not export. They can also use every module
     * of the JDK and of the given directories, as far as those export it.
     */
    public List<String> compileTests(SourceModule tests, Path outputDirectory, Path moduleOutput,
                                     Collection<Path> dependencyOutputs) throws IOException {
        String module = tests.name();
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (var files = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            Files.createDirectories(outputDirectory);
            files.setLocationFromPaths(StandardLocation.CLASS_OUTPUT, List.of(outputDirectory));
            files.setLocationFromPaths(StandardLocation.MODULE_PATH, Stream.concat(
                    Stream.of(frameworkJar, moduleOutput), dependencyOutputs.stream()).toList());
            files.setLocationFromPaths(StandardLocation.CLASS_PATH, libraries);

            List<String> others = new ArrayList<>(ModuleDeclarations.JDK_MODULES);
            for (Path output : dependencyOutputs) others.add(ModuleDeclarations.nameIn(output));
            others.add("jolt");
            List<String> options = new ArrayList<>(List.of("-nowarn", "-proc:none",
                    "--add-modules", module + "," + String.join(",", others),
                    "--add-reads", module + "=" + String.join(",", others) + ",ALL-UNNAMED",
                    // The compiler needs a path. It is asked for the sources, which are not in files.
                    "--patch-module", module + "=" + outputDirectory));
            if (!libraries.isEmpty())
                for (Path output : dependencyOutputs)
                    options.addAll(List.of("--add-reads", ModuleDeclarations.nameIn(output) + "=ALL-UNNAMED"));
            ModuleCompiler.ClassRecorder recorder = new ModuleCompiler.ClassRecorder(new PatchedModule(files, module));
            boolean compiled = compiler.getTask(null, recorder, diagnostics, options, null,
                    tests.sources().stream().map(SourceFile::toFileObject).toList()).call();
            if (!compiled) return ModuleCompiler.errorsIn(diagnostics, module, Object::toString);
            return ModuleCompiler.misnamedErrors(tests, recorder.written, outputDirectory);
        }
    }

    /** Compiles sources by the binary names of their classes on a class path, which knows no exports. Returns the errors. */
    public List<String> compileGenerated(String module, Map<String, String> sources, Path outputDirectory,
                                         Collection<Path> classPath) throws IOException {
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (var files = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            Files.createDirectories(outputDirectory);
            files.setLocationFromPaths(StandardLocation.CLASS_OUTPUT, List.of(outputDirectory));
            files.setLocationFromPaths(StandardLocation.CLASS_PATH, Stream.of(classPath.stream(),
                    Stream.of(frameworkJar), libraries.stream()).flatMap(part -> part).toList());
            List<GeneratedSource> units = sources.entrySet().stream()
                    .map(source -> new GeneratedSource(source.getKey(), source.getValue())).toList();
            boolean compiled = compiler.getTask(null, new CompilerFiles(files), diagnostics,
                    List.of("-nowarn", "-proc:none", "--add-modules", String.join(",", ModuleDeclarations.JDK_MODULES)), null,
                    units).call();
            return compiled ? List.of() : ModuleCompiler.errorsIn(diagnostics, module, Object::toString);
        }
    }

    /** Writes classes by their binary names to a directory. */
    public static void write(Map<String, byte[]> classes, Path outputDirectory) throws IOException {
        for (String name : classes.keySet())
            Files.createDirectories(CompiledClasses.fileOf(name, outputDirectory).getParent());
        ModuleCompiler.write(classes, outputDirectory);
    }

    /** Assigns every source to one module. The standard files only know those that are in the path of the module. */
    private static final class PatchedModule extends CompilerFiles {
        private final String module;

        PatchedModule(JavaFileManager files, String module) {
            super(files);
            this.module = module;
        }

        @Override
        public Location getLocationForModule(Location location, JavaFileObject file) throws IOException {
            return location == StandardLocation.PATCH_MODULE_PATH
                    ? super.getLocationForModule(location, module) : super.getLocationForModule(location, file);
        }
    }

    private static final class GeneratedSource extends SimpleJavaFileObject {
        private final String text;

        GeneratedSource(String binaryName, String text) {
            super(URI.create("generated:///" + binaryName.replace('.', '/') + Kind.SOURCE.extension), Kind.SOURCE);
            this.text = text;
        }

        @Override public CharSequence getCharContent(boolean ignoreEncodingErrors) { return text; }
    }
}
