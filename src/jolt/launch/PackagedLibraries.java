package jolt.launch;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.NoSuchFileException;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

/** The libraries beside a released JAR. The JVM ignores missing ones, so their classes would only fail at their first use. */
final class PackagedLibraries {
    /** Libraries of the release cannot be used. */
    static final class UnusableException extends Exception {
        private static final long serialVersionUID = 1;

        private final transient List<String> lines;

        private UnusableException(List<String> lines) {
            super(lines.toString());
            this.lines = List.copyOf(lines);
        }

        List<String> lines() { return lines; }
    }

    private PackagedLibraries() {}

    /** Opens every library that the manifest of the released JAR names. */
    static void check() throws UnusableException, IOException, URISyntaxException {
        URI location = PackagedLibraries.class.getProtectionDomain().getCodeSource().getLocation().toURI();
        List<String> errors = new ArrayList<>();
        for (String address : addressesIn(fileOf(location))) {
            File library = fileOf(location.resolve(address));
            try {
                new JarFile(library).close();
            } catch (NoSuchFileException e) {
                errors.add("missing library: " + library);
            } catch (IOException e) {
                errors.add("cannot read the library " + library + ": " + e);
            }
        }
        if (!errors.isEmpty()) throw new UnusableException(errors);
    }

    /**
     * Decodes the address like the classloader of the JVM, also if file names do not have the encoding UTF-8. Unlike a
     * {@link java.nio.file.Path}, a file can have a name that this encoding cannot represent, and fails only when it is opened.
     */
    private static File fileOf(URI address) { return new File(address.getPath()); }

    /** The classes can also be in a directory, which has no manifest for the JVM. */
    private static List<String> addressesIn(File jar) throws IOException {
        if (jar.isDirectory()) return List.of();
        try (JarFile release = new JarFile(jar)) {
            Manifest manifest = release.getManifest();
            String classPath = manifest == null ? null : manifest.getMainAttributes().getValue(Attributes.Name.CLASS_PATH);
            return classPath == null ? List.of() : List.of(classPath.split(" "));
        }
    }
}
