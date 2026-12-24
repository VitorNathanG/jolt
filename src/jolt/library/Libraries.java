package jolt.library;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipFile;
import jolt.library.LibraryFile.Entry;
import jolt.source.ReservedPackages;

/**
 * The libraries of an application in the order of the class path, the packages with their classes, and the text of the file
 * that lists them.
 */
public record Libraries(Path file, String text, List<Library> all, Set<String> packages) {
    private static final String CLASS = ".class";

    public Libraries {
        all = List.copyOf(all);
        packages = Set.copyOf(packages);
    }

    /** The JAR of a library with its SHA-256 checksum. */
    public record Library(Path jar, String checksum) {
        /** Whether a file has the content of the library. */
        public boolean isIn(Path file) throws IOException { return checksumOf(file).equals(checksum); }
    }

    public List<Path> jars() { return all.stream().map(Library::jar).toList(); }

    /** A library with the binary names of its classes. */
    private record Content(Entry entry, Library library, Set<String> classes) {
        Set<String> packages() {
            return classes.stream().filter(name -> name.indexOf('.') > 0)
                    .map(name -> name.substring(0, name.lastIndexOf('.'))).collect(Collectors.toCollection(TreeSet::new));
        }
    }

    /** Finds the JARs of all listed libraries in the directory of the user or in Maven Central, and checks them. */
    public static Libraries of(LibraryFile file, Consumer<String> log) throws LibraryException {
        return file.listsLibraries() ? of(file, directory(), LibraryRepository.central(log))
                : new Libraries(file.path(), file.text(), List.of(), Set.of());
    }

    private static Path directory() throws LibraryException {
        String home = System.getProperty("user.home");
        if (home == null || home.isEmpty() || home.equals("?"))
            throw new LibraryException(List.of("the libraries need the system property user.home"));
        return Path.of(home, ".jolt", "libraries").toAbsolutePath();
    }

    /** Finds the JARs of all listed libraries in a directory, or else in a repository, and checks them. */
    public static Libraries of(LibraryFile file, Path directory, LibraryRepository repository) throws LibraryException {
        List<Content> contents = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        for (Entry entry : file.entries()) {
            Path jar = entry.jarIn(directory);
            try {
                // A broken link, or a directory without access, is not a missing file.
                Optional<Content> content = Files.notExists(jar, LinkOption.NOFOLLOW_LINKS)
                        ? download(entry, jar, repository, errors) : contentOf(entry, jar, jar, jar.toString(), errors);
                content.ifPresent(contents::add);
            } catch (IOException e) {
                errors.add(entry.error("cannot read " + jar + " as a JAR: " + e));
            }
        }
        errors.addAll(conflictsBetween(contents));
        if (!errors.isEmpty()) throw new LibraryException(errors);
        return new Libraries(file.path(), file.text(), contents.stream().map(Content::library).toList(),
                contents.stream().flatMap(content -> content.packages().stream()).collect(Collectors.toSet()));
    }

    /** Keeps the JAR only if the entry has its checksum. */
    private static Optional<Content> download(Entry entry, Path jar, LibraryRepository repository, List<String> errors) {
        URI address = repository.addressOf(entry);
        try {
            Path file = Files.createTempFile(Files.createDirectories(jar.getParent()), ".download-", null);
            try {
                repository.download(entry, file);
                Optional<Content> content = contentOf(entry, file, jar, address.toString(), errors);
                if (content.isPresent() && entry.checksum().isPresent())
                    Files.move(file, jar, StandardCopyOption.ATOMIC_MOVE);
                return content;
            } finally {
                Files.deleteIfExists(file);
            }
        } catch (IOException e) {
            errors.add(entry.error("cannot download " + entry.name() + " from " + address + ": " + e + "; place its JAR at "
                    + jar));
            return Optional.empty();
        }
    }

    /**
     * Checks a file that is or will be the JAR of the entry. Errors name its origin. Without a checksum, it adds an error and
     * still returns the content, so that conflicts are reported too.
     */
    private static Optional<Content> contentOf(Entry entry, Path file, Path jar, String origin, List<String> errors)
            throws IOException {
        String found = checksumOf(file);
        if (entry.checksum().isPresent() && !entry.checksum().get().equals(found)) {
            errors.add(entry.error(origin + " is not the pinned file; expected sha256:" + entry.checksum().get()
                    + ", found sha256:" + found));
            return Optional.empty();
        }
        Content content = new Content(entry, new Library(jar, found), classesIn(file));
        if (entry.checksum().isEmpty())
            errors.add(entry.error(entry.name() + " has no checksum; compare that of " + origin
                    + " with the one of its publisher and use the line: " + entry.lineWith(found)));
        return Optional.of(content);
    }

    /** The present text of the file, or nothing if it cannot be read. */
    public Optional<String> presentText() {
        try {
            return Optional.of(LibraryFile.textOf(file));
        } catch (LibraryException e) {
            return Optional.empty();
        }
    }

    private static String checksumOf(Path jar) throws IOException {
        try (InputStream file = Files.newInputStream(jar);
             DigestInputStream content = new DigestInputStream(file, MessageDigest.getInstance("SHA-256"))) {
            content.transferTo(OutputStream.nullOutputStream());
            return HexFormat.of().formatHex(content.getMessageDigest().digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("every JDK has SHA-256", e);
        }
    }

    /** The classes that the running JDK finds, without the declarations of modules and packages. */
    private static Set<String> classesIn(Path jar) throws IOException {
        try (JarFile content = new JarFile(jar.toFile(), true, ZipFile.OPEN_READ, Runtime.version())) {
            return content.versionedStream()
                    .map(JarEntry::getName)
                    .filter(name -> name.endsWith(CLASS) && !name.startsWith("META-INF/"))
                    .map(name -> name.substring(0, name.length() - CLASS.length()).replace('/', '.'))
                    .filter(name -> !name.equals("module-info") && !name.endsWith("package-info"))
                    .collect(Collectors.toCollection(TreeSet::new));
        }
    }

    private static List<String> conflictsBetween(List<Content> contents) {
        List<String> errors = new ArrayList<>();
        for (int index = 0; index < contents.size(); index++) {
            Content library = contents.get(index);
            List<String> reserved = library.packages().stream()
                    .filter(name -> ReservedPackages.reservationOf(name).isPresent()).toList();
            if (!reserved.isEmpty())
                errors.add(library.entry().error(library.entry().name()
                        + " has packages that are reserved for the JDK or Jolt: " + reserved));
            contents.stream().limit(index).flatMap(earlier -> repeatedClasses(library, earlier).stream()).forEach(errors::add);
        }
        return errors;
    }

    private static Optional<String> repeatedClasses(Content library, Content earlier) {
        List<String> repeated = library.classes().stream().filter(earlier.classes()::contains).toList();
        if (repeated.isEmpty()) return Optional.empty();
        int others = repeated.size() - 1;
        return Optional.of(library.entry().error(library.entry().name() + " and " + earlier.entry().name()
                + " both have the class " + repeated.getFirst()
                + (others == 0 ? "" : " and " + others + (others == 1 ? " other" : " others"))));
    }
}
