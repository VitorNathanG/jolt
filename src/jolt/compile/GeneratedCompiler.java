package jolt.compile;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;

/** Compiles generated sources on a class path, which knows no exports, and writes them to files for people. */
public final class GeneratedCompiler {
    private final JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
    private final Path frameworkJar;
    private final List<Path> libraries;

    public GeneratedCompiler(Path frameworkJar, List<Path> libraries) {
        this.frameworkJar = frameworkJar;
        this.libraries = List.copyOf(libraries);
    }

    /**
     * Compiles sources by the binary names of their classes. Returns the errors. The output directory must
     * not have a module declaration, which would make the classes a part of that module.
     */
    public List<String> compile(String module, Map<String, String> sources, Path outputDirectory, Collection<Path> classPath)
            throws IOException {
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (var files = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            Files.createDirectories(outputDirectory);
            files.setLocationFromPaths(StandardLocation.CLASS_OUTPUT, List.of(outputDirectory));
            files.setLocationFromPaths(StandardLocation.CLASS_PATH, Stream.of(classPath.stream(),
                    Stream.of(frameworkJar), libraries.stream()).flatMap(part -> part).toList());
            List<GeneratedSource> units = new TreeMap<>(sources).entrySet().stream()
                    .map(source -> new GeneratedSource(source.getKey(), source.getValue())).toList();
            for (String name : sources.keySet()) Files.createDirectories(CompiledClasses.fileOf(name, outputDirectory).getParent());
            ModuleCompiler.ClassRecorder recorder = new ModuleCompiler.ClassRecorder(new ExactNames(files));
            boolean compiled = compiler.getTask(null, recorder, diagnostics,
                    List.of("-nowarn", "-proc:none", "-implicit:none", "--add-modules", String.join(",", ModuleDeclarations.JDK_MODULES)), null,
                    units).call();
            return compiled ? ModuleCompiler.misnamedErrors(module, recorder.written, outputDirectory)
                    : ModuleCompiler.errorsIn(diagnostics, module, GeneratedCompiler::textOf);
        }
    }

    /** The user has not written the source, so the message names the class and shows the line. */
    private static String textOf(Diagnostic<? extends JavaFileObject> diagnostic) {
        return diagnostic.getSource() instanceof GeneratedSource source
                ? "cannot generate " + source.binaryName + ": line " + diagnostic.getLineNumber() + ": " + diagnostic.getMessage(null)
                        + "\n" + source.text.lines().skip(Math.max(0, diagnostic.getLineNumber() - 1)).findFirst().orElse("")
                : diagnostic.toString();
    }

    /** Writes the sources to files in directories with the names of their packages. */
    public static void write(Map<String, String> sources, Path directory) throws IOException {
        for (var source : sources.entrySet()) {
            Path file = fileOf(source.getKey(), directory);
            Files.createDirectories(file.getParent());
            Files.writeString(file, source.getValue());
        }
    }

    /** The sources that were written to a directory, by the binary names of their classes. */
    public static Map<String, String> read(Path directory) throws IOException {
        Map<String, String> sources = new TreeMap<>();
        try (Stream<Path> files = Files.walk(directory)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                String name = directory.relativize(file).toString().replace(File.separatorChar, '.');
                sources.put(name.substring(0, name.length() - ".java".length()), Files.readString(file));
            }
        }
        return sources;
    }

    public static Path fileOf(String binaryName, Path directory) { return directory.resolve(binaryName.replace('.', '/') + ".java"); }

    /**
     * Finds only classes of the package that is asked for. On a file system that ignores case, its path also leads to one whose name
     * differs in case.
     */
    private static final class ExactNames extends ForwardingJavaFileManager<StandardJavaFileManager> {
        ExactNames(StandardJavaFileManager files) { super(files); }

        @Override
        public Iterable<JavaFileObject> list(Location location, String packageName, Set<JavaFileObject.Kind> kinds, boolean recurse)
                throws IOException {
            Iterable<JavaFileObject> found = super.list(location, packageName, kinds, recurse);
            if (location != StandardLocation.CLASS_PATH || packageName.isEmpty()) return found;
            Path expected = Path.of(packageName.replace('.', File.separatorChar));
            Map<Path, Boolean> checked = new HashMap<>();
            List<JavaFileObject> exact = new ArrayList<>();
            for (JavaFileObject file : found) {
                Path parent = fileManager.asPath(file).getParent();
                // Names in a JAR are exact.
                if (parent.getFileSystem() != FileSystems.getDefault()) exact.add(file);
                else {
                    if (!checked.containsKey(parent)) checked.put(parent, parent.toRealPath().endsWith(expected));
                    if (checked.get(parent)) exact.add(file);
                }
            }
            return exact;
        }
    }

    private static final class GeneratedSource extends SimpleJavaFileObject {
        private final String binaryName;
        private final String text;

        GeneratedSource(String binaryName, String text) {
            super(URI.create("generated:///" + binaryName.replace('.', '/') + Kind.SOURCE.extension), Kind.SOURCE);
            this.binaryName = binaryName;
            this.text = text;
        }

        @Override public CharSequence getCharContent(boolean ignoreEncodingErrors) { return text; }
    }
}
