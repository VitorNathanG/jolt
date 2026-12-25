package jolt.source;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;

/**
 * One source file with the exact text used for discovery, comparison, and compilation. Two are equal if they have the
 * same path and text, which determine the names.
 */
public final class SourceFile {
    /** The name of directories with source that Jolt generates. Java files below them are never read, also if they are in a source root. */
    public static final String GENERATED = "jolt-generated-source";
    private static final String EXTENSION = ".java";

    private final Path path;
    private final String text;
    private final SourceNames names;

    public SourceFile(Path path, String text) {
        this.path = path;
        this.text = text;
        names = SourceNames.of(this);
    }

    /**
     * Takes over a known source with the same path and text, which is faster than parsing it again. One with an error is
     * parsed again, because the parser can fail for lack of stack, which depends on more than the text.
     */
    static SourceFile read(Path path, Map<Path, SourceFile> known) throws IOException {
        try {
            String text = Files.readString(path, StandardCharsets.UTF_8);
            SourceFile previous = known.get(path);
            boolean reusable = previous != null && previous.text.equals(text) && previous.names.error().isEmpty();
            return reusable ? previous : new SourceFile(path, text);
        } catch (CharacterCodingException e) {
            throw new SourceEncodingException(path, e);
        }
    }

    public Path path() { return path; }
    public String text() { return text; }
    SourceNames names() { return names; }

    /** Whether the file is the declaration of a Java module. */
    boolean isDeclaration() { return path.endsWith("module-info.java"); }

    /** The name of the file without its extension, which is that of its public type. */
    String typeName() {
        String name = path.getFileName().toString();
        return name.substring(0, name.length() - EXTENSION.length());
    }

    /**
     * The name of the file in class files. The compiler takes it from the URI, which can represent more characters than a
     * path, whose text depends on the locale.
     */
    String nameInClassFiles() {
        String location = path.toUri().getPath();
        return location.substring(location.lastIndexOf('/') + 1);
    }

    /** Whether a path is a Java source that Jolt did not generate: a regular file or a link to one, but not a directory or a dangling link. */
    static boolean isSource(Path path) {
        return path.toString().endsWith(EXTENSION) && Files.isRegularFile(path) && !isGenerated(path);
    }

    private static boolean isGenerated(Path path) {
        for (Path part : path) if (part.toString().equals(GENERATED)) return true;
        return false;
    }

    /** Gives the compiler this text under the path of the file, whose present content can differ. */
    public JavaFileObject toFileObject() { return new Text(this); }

    @Override
    public boolean equals(Object other) {
        return other instanceof SourceFile source && path.equals(source.path) && text.equals(source.text);
    }

    @Override public int hashCode() { return Objects.hash(path, text); }
    @Override public String toString() { return path.toString(); }

    private static final class Text extends SimpleJavaFileObject {
        private final SourceFile source;

        Text(SourceFile source) {
            super(source.path.toUri(), Kind.SOURCE);
            this.source = source;
        }

        @Override public String getName() { return source.path.toString(); }
        @Override public CharSequence getCharContent(boolean ignoreEncodingErrors) { return source.text; }
    }
}
