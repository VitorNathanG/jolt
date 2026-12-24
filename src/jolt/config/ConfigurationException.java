package jolt.config;

import java.util.List;
import java.util.Optional;

/** The configuration cannot be used. Neither its messages nor a cause contain a value, which can be a secret. */
public sealed class ConfigurationException extends RuntimeException permits UnreadableFileException {
    private static final long serialVersionUID = 1;

    /** What is wrong, with the {@link Class#getName} of the record that needs it, if one does. */
    public record Error(Optional<String> record, String text) {
        /** The error as it is reported. */
        public String line() { return "configuration error: " + text; }
    }

    private final transient List<Error> errors;

    ConfigurationException(List<Error> errors) {
        super(errors.size() + " configuration errors");
        this.errors = List.copyOf(errors);
    }

    public ConfigurationException(String text) { this(List.of(new Error(Optional.empty(), text))); }

    public List<Error> errors() { return errors; }

    public List<String> lines() { return errors.stream().map(Error::line).toList(); }
}
