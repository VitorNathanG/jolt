package jolt.release;

import jolt.compile.CompiledClasses;
import jolt.source.ResourceFile;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.SequencedMap;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/** Collects classes and resource files and writes them to a JAR whose bytes depend only on its content. */
final class ReleaseJar {
    /** The packages of the framework that a released application can use. */
    private static final Set<String> FRAMEWORK_PACKAGES = Set.of("jolt/api", "jolt/cache", "jolt/config", "jolt/http",
            "jolt/json", "jolt/launch", "jolt/lifecycle", "jolt/spi", "jolt/web", "jolt/web/runtime", "jolt/web/spi");
    private static final String SUFFIX = ".class";
    /** Written as a local time, so that the time zone of the build has no influence. */
    private static final LocalDateTime TIME = LocalDateTime.of(2000, 1, 1, 0, 0);

    /** Writes the content of an entry. */
    private interface Content {
        void writeTo(OutputStream target) throws IOException;
    }

    private final SortedMap<String, Content> entries = new TreeMap<>();

    void addFramework(Path frameworkJar) throws IOException {
        try (ZipFile framework = new ZipFile(frameworkJar.toFile())) {
            for (ZipEntry entry : framework.stream().toList()) {
                String name = entry.getName();
                if (!name.endsWith(SUFFIX) || !FRAMEWORK_PACKAGES.contains(name.substring(0, name.lastIndexOf('/')))) continue;
                byte[] content = framework.getInputStream(entry).readAllBytes();
                add(name, target -> target.write(content));
            }
        }
    }

    /** Leaves out the declaration of the module, which has no meaning on a class path. */
    void addModule(Path output) throws IOException {
        for (Path file : CompiledClasses.under(output))
            addClass(CompiledClasses.binaryName(output, file), Files.readAllBytes(file));
    }

    /** The files are read only when the JAR is written, which fails if one changed. */
    void addResources(List<ResourceFile> files) { files.forEach(file -> add(file.name(), file::copyTo)); }

    private void addClass(String binaryName, byte[] content) { add(binaryName.replace('.', '/') + SUFFIX, target -> target.write(content)); }

    private void add(String name, Content content) {
        if (entries.putIfAbsent(name, content) != null) throw new IllegalStateException("duplicate entry " + name);
    }

    /** The attributes are added to the manifest in their order. */
    void write(Path jar, SequencedMap<Attributes.Name, String> attributes) throws IOException {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        attributes.forEach(manifest.getMainAttributes()::put);
        ByteArrayOutputStream text = new ByteArrayOutputStream();
        manifest.write(text);
        try (ZipOutputStream content = new ZipOutputStream(Files.newOutputStream(jar))) {
            write(content, JarFile.MANIFEST_NAME, text::writeTo);
            for (var entry : entries.entrySet()) write(content, entry.getKey(), entry.getValue());
        }
    }

    private static void write(ZipOutputStream jar, String name, Content content) throws IOException {
        ZipEntry entry = new ZipEntry(name);
        entry.setTimeLocal(TIME);
        jar.putNextEntry(entry);
        content.writeTo(jar);
        jar.closeEntry();
    }
}
