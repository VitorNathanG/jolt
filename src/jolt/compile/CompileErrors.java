package jolt.compile;

import jolt.model.Position;
import jolt.model.WiringException;

import java.util.stream.Collectors;

/** The common form of errors about the sources of a module. */
public final class CompileErrors {
    private CompileErrors() {}

    static String in(String module, String text) { return "compile error [" + module + "] " + text; }

    /** Looks like an error of the compiler: the place, the message, the line, and a marker below the position. */
    public static String of(WiringException.Error error) {
        Position position = error.position();
        String indentation = position.text().substring(0, position.offset()).chars()
                .mapToObj(character -> character == '\t' ? "\t" : " ").collect(Collectors.joining());
        return in(error.module(), position.file() + ":" + position.line() + ": error: " + error.message()
                + "\n" + position.text() + "\n" + indentation + "^");
    }
}
