package jolt.web;

/** Signals malformed input that Jolt should expose as HTTP 400. */
public final class BodyDecodeException extends RuntimeException {
    public BodyDecodeException(String message) { super(message); }
    public BodyDecodeException(String message, Throwable cause) { super(message, cause); }
}
