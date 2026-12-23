package jolt.source;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/** One source file with the exact text used for discovery, comparison, and compilation. */
public record SourceFile(Path path, String text) {
    private static final String EXTENSION = ".java";

    static SourceFile read(Path path) throws IOException {
        try {
            return new SourceFile(path, Files.readString(path, StandardCharsets.UTF_8));
        } catch (CharacterCodingException e) {
            throw new SourceEncodingException(path, e);
        }
    }

    /** Whether the file is the declaration of a Java module. */
    boolean isDeclaration() { return path.endsWith("module-info.java"); }

    /** The name of the file without its extension, which is that of its public type. */
    String typeName() {
        String name = path.getFileName().toString();
        return name.substring(0, name.length() - EXTENSION.length());
    }

    /** A module declaration has no package. */
    Optional<String> declaredPackage() { return isDeclaration() ? Optional.empty() : PackageDeclaration.in(text); }

    /** Whether a path is a Java source: a regular file or a link to one, but not a directory or a dangling link. */
    static boolean isSource(Path path) {
        return path.toString().endsWith(EXTENSION) && Files.isRegularFile(path);
    }
}
