package jolt.library;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The file that lists the libraries of an application, one in a line. */
public final class LibraryFile {
    private static final String NAME = "libraries.txt";

    /** A name of a directory, so not only dots. */
    private static final String PART = "\\.*[A-Za-z0-9_-][A-Za-z0-9._-]*";
    private static final Pattern LINE = Pattern.compile(
            "(" + PART + "):(" + PART + "):(" + PART + ")(?:\\s+sha256:([0-9A-Fa-f]{64}))?");

    /** A library in a line, whose checksum can still be missing. */
    record Entry(int line, String group, String artifact, String version, Optional<String> checksum) {
        String name() { return group + ":" + artifact + ":" + version; }

        String lineWith(String givenChecksum) { return name() + " sha256:" + givenChecksum; }

        String error(String text) { return LibraryFile.error(line, text); }

        String jarName() { return artifact + "-" + version + ".jar"; }

        Path jarIn(Path directory) {
            return directory.resolve(group).resolve(artifact).resolve(version).resolve(jarName());
        }
    }

    private final Path path;
    private final String text;
    private final List<Entry> entries;

    private LibraryFile(Path path, String text, List<Entry> entries) {
        this.path = path;
        this.text = text;
        this.entries = List.copyOf(entries);
    }

    /** Reads the file in a source root and checks its form. */
    public static LibraryFile in(Path sourceRoot) throws LibraryException {
        Path path = sourceRoot.resolve(NAME);
        String text = textOf(path);
        return new LibraryFile(path, text, entriesIn(text));
    }

    public boolean listsLibraries() { return !entries.isEmpty(); }

    Path path() { return path; }

    String text() { return text; }

    List<Entry> entries() { return entries; }

    /** A missing file is empty. */
    static String textOf(Path file) throws LibraryException {
        try {
            return Files.readString(file);
        } catch (NoSuchFileException e) {
            return "";
        } catch (CharacterCodingException e) {
            throw new LibraryException(List.of("not valid UTF-8: " + file));
        } catch (IOException e) {
            throw new LibraryException(List.of("cannot read " + file + ": " + e));
        }
    }

    private static List<Entry> entriesIn(String text) throws LibraryException {
        List<Entry> entries = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        Map<String, Integer> lines = new HashMap<>();
        int number = 0;
        for (String line : text.lines().map(String::strip).toList()) {
            number++;
            if (line.isEmpty() || line.startsWith("#")) continue;
            Matcher parts = LINE.matcher(line);
            if (!parts.matches()) {
                errors.add(error(number, "expected group:artifact:version sha256:<64 hexadecimal digits>, found: " + line));
                continue;
            }
            Integer earlier = lines.putIfAbsent(parts.group(1) + ":" + parts.group(2), number);
            if (earlier != null)
                errors.add(error(number, parts.group(1) + ":" + parts.group(2) + " is already in line " + earlier));
            entries.add(new Entry(number, parts.group(1), parts.group(2), parts.group(3),
                    Optional.ofNullable(parts.group(4)).map(checksum -> checksum.toLowerCase(Locale.ROOT))));
        }
        if (!errors.isEmpty()) throw new LibraryException(errors);
        return entries;
    }

    private static String error(int line, String text) { return NAME + ":" + line + ": " + text; }
}
