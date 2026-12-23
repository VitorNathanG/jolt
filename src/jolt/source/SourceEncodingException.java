package jolt.source;

import java.nio.file.Path;

/** A source is not valid UTF-8, which reading it again cannot fix. */
public final class SourceEncodingException extends RuntimeException {
    SourceEncodingException(Path path, Throwable cause) { super("not valid UTF-8: " + path, cause); }
}
