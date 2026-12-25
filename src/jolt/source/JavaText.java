package jolt.source;

import java.util.stream.Collectors;

/** Writes texts as in a Java source. */
public final class JavaText {
    private JavaText() {}

    /** A string literal. */
    public static String literal(String text) {
        return text.chars().mapToObj(character -> escaped((char) character)).collect(Collectors.joining("", "\"", "\""));
    }

    public static String literal(char character) { return "'" + escaped(character) + "'"; }

    private static String escaped(char character) {
        return switch (character) {
            case '"' -> "\\\"";
            case '\'' -> "\\'";
            case '\\' -> "\\\\";
            case '\n' -> "\\n";
            case '\r' -> "\\r";
            case '\t' -> "\\t";
            // A file cannot have half of a surrogate pair.
            default -> Character.isISOControl(character) || Character.isSurrogate(character) ? "\\u%04x".formatted((int) character)
                    : String.valueOf(character);
        };
    }
}
