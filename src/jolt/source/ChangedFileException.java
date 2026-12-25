package jolt.source;

import java.io.IOException;
import java.nio.file.Path;

/** A file no longer has the content that was read for a version, or no longer exists. */
public final class ChangedFileException extends IOException {
    private static final long serialVersionUID = 1;

    ChangedFileException(Path file) { super(file + " changed after it was read"); }

    /** The caller logs the description of this exception. */
    @Override public String toString() { return getMessage(); }
}
