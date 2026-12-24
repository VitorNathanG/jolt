package jolt.json;

/** A value that JSON cannot represent. The message has the place in the value and the reason, but no part of a text in it. */
public final class JsonWriteException extends IllegalArgumentException {
    private final String reason;
    /** Grows from the inner to the outer values while they are left. */
    private String path = "";
    private boolean isComplete;

    JsonWriteException(String reason) { this.reason = reason; }

    JsonWriteException within(String step) {
        if (!isComplete) path = step + path;
        return this;
    }

    /** Must be called when the whole value is left. An accessor of another value can throw the exception again. */
    JsonWriteException complete() {
        isComplete = true;
        return this;
    }

    @Override
    public String getMessage() { return path.isEmpty() ? reason : JsonRecord.withoutDot(path) + ": " + reason; }
}
