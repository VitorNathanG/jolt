package jolt.library;

import java.util.List;

/** The libraries of an application cannot be used. */
public final class LibraryException extends Exception {
    private static final long serialVersionUID = 1;

    private final transient List<String> errors;

    LibraryException(List<String> errors) {
        super(String.join("\n", errors));
        this.errors = List.copyOf(errors);
    }

    /** One line for each error, never empty. */
    public List<String> errors() { return errors; }
}
