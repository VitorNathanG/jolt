package jolt.library;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

/** Compiles sources into the JAR of a library and puts it into a directory of libraries. */
public final class LibraryBuilder {
    private static final String VERSIONED = "META-INF/versions/25/";

    private final Path working;
    private final String artifact;
    private final Map<String, byte[]> entries = new TreeMap<>();
    private final List<Path> classPath = new ArrayList<>();
    private String manifestClassPath;

    /** Uses new directories in the given one. The group is com.acme and the version 1.0. */
    public LibraryBuilder(Path directory, String artifact) throws IOException {
        this.working = Files.createTempDirectory(directory, artifact);
        this.artifact = artifact;
    }

    public static Libraries noLibraries(Path sourceRoot) {
        return new Libraries(sourceRoot.resolve("libraries.txt"), "", List.of(), Set.of());
    }

    /** The JAR of a library, and what its line in the file has. */
    public record Library(Path jar, String name, String checksum) {
        public String line() { return name + " sha256:" + checksum; }
    }

    /** Sources that are compiled later can use the classes of the library. */
    public LibraryBuilder using(Library library) {
        classPath.add(library.jar());
        return this;
    }

    /** The file is the path of the source, such as {@code base/Base.java}. */
    public LibraryBuilder source(String file, String text) throws IOException { return compile("", file, text); }

    /** A source whose classes replace the others in Java 25 and later. */
    public LibraryBuilder newerSource(String file, String text) throws IOException {
        return compile(VERSIONED, file, text);
    }

    public LibraryBuilder resource(String name, String text) {
        entries.put(name, text.getBytes(StandardCharsets.UTF_8));
        return this;
    }

    /** Names other JARs in the manifest, relative to the place of this one. */
    public LibraryBuilder withClassPath(String files) {
        manifestClassPath = files;
        return this;
    }

    public LibraryBuilder without(String entry) {
        assertTrue(entries.remove(entry) != null, entries.keySet()::toString);
        return this;
    }

    private LibraryBuilder compile(String prefix, String file, String text) throws IOException {
        Path root = Files.createTempDirectory(working, "sources");
        Path source = root.resolve(file);
        Files.createDirectories(source.getParent());
        Files.writeString(source, text);
        Path output = Files.createTempDirectory(working, "classes");
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        StringWriter messages = new StringWriter();
        try (var files = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            assertTrue(compiler.getTask(messages, files, null, List.of("-proc:none", "-d", output.toString(), "-cp",
                            classPath.stream().map(Path::toString).collect(Collectors.joining(File.pathSeparator))),
                    null, files.getJavaFileObjects(source)).call(), messages::toString);
        }
        classPath.add(output);
        try (Stream<Path> classes = Files.walk(output)) {
            for (Path type : classes.filter(Files::isRegularFile).toList())
                entries.put(prefix + output.relativize(type), Files.readAllBytes(type));
        }
        return this;
    }

    /** Writes the JAR to its place in a directory of libraries. */
    public Library install(Path libraries) throws IOException {
        Path jar = libraries.resolve("com.acme").resolve(artifact).resolve("1.0").resolve(artifact + "-1.0.jar");
        Files.createDirectories(jar.getParent());
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        if (manifestClassPath != null) manifest.getMainAttributes().put(Attributes.Name.CLASS_PATH, manifestClassPath);
        if (entries.keySet().stream().anyMatch(name -> name.startsWith(VERSIONED)))
            manifest.getMainAttributes().put(Attributes.Name.MULTI_RELEASE, "true");
        try (OutputStream file = Files.newOutputStream(jar); JarOutputStream content = new JarOutputStream(file, manifest)) {
            for (var entry : entries.entrySet()) {
                content.putNextEntry(new ZipEntry(entry.getKey()));
                content.write(entry.getValue());
                content.closeEntry();
            }
        }
        return new Library(jar, "com.acme:" + artifact + ":1.0", checksumOf(jar));
    }

    static String checksumOf(Path file) throws IOException {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }
}
