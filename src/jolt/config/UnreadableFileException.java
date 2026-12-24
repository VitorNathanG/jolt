package jolt.config;

/** The configuration file exists but cannot be read, which can be different at the next attempt. */
public final class UnreadableFileException extends ConfigurationException {
    private static final long serialVersionUID = 1;

    UnreadableFileException(String text) { super(text); }
}
