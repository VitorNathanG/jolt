package jolt.model;

import java.util.Objects;

/** A place in a compiled source: its line, counted from one and without its terminator, and the offset in that line. */
public record Position(String file, int line, String text, int offset) {
    public Position {
        Objects.requireNonNull(file);
        Objects.requireNonNull(text);
    }
}
