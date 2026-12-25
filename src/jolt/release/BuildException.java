package jolt.release;

import java.util.List;

/** The application or the target cannot be used for a build. The errors are for the user. */
public final class BuildException extends Exception {
    private final transient List<String> errors;

    public BuildException(List<String> errors) {
        super(String.join("\n", errors));
        this.errors = List.copyOf(errors);
    }

    public List<String> errors() { return errors; }
}
