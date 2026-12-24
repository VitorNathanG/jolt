package jolt.json;

/**
 * A text that is not JSON, or whose values do not have the expected type. The message has the place and the reason, but no part of the
 * text, which can contain secrets.
 */
public final class JsonException extends RuntimeException {
    private final String position;
    private final String reason;
    /** Grows from the inner to the outer values while they are left. */
    private String path = "";

    JsonException(String message) { this("", message); }

    /** The position has the line and column. */
    JsonException(String position, String reason) {
        this.position = position;
        this.reason = reason;
    }

    JsonException within(String step) {
        path = step + path;
        return this;
    }

    @Override
    public String getMessage() {
        if (path.isEmpty()) return position.isEmpty() ? reason : position + ": " + reason;
        return position + ", " + JsonRecord.withoutDot(path) + ": " + reason;
    }
}
