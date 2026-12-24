package jolt.json;

/** A text that is not JSON. The message has the place and the reason, but no part of the text, which can contain secrets. */
public final class JsonException extends RuntimeException {
    JsonException(String message) { super(message); }
}
