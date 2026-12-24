package jolt.model;

import java.util.List;

/** The dependencies between the objects of an application cannot be satisfied. */
public final class WiringException extends RuntimeException {
    /** The position is in a source of the module. */
    public record Error(String module, String message, Position position) {}

    private final transient List<Error> errors;

    WiringException(List<Error> errors) {
        super(errors.size() + " wiring errors");
        this.errors = List.copyOf(errors);
    }

    public List<Error> errors() { return errors; }
}
