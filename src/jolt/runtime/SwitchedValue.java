package jolt.runtime;

/** A value that a reload replaces while requests and threads of the application read it. Compared by identity. */
final class SwitchedValue<T> {
    private volatile T newest;

    SwitchedValue(T initial) { newest = initial; }

    /**
     * The value of the version to which the running request belongs. Outside of a request, or if that version did not have
     * this value, it is the newest one.
     */
    T get() { return ObjectVersion.select(this, newest); }

    T newest() { return newest; }

    /** Prepares a change, whose action cannot fail. */
    Change changeTo(T next) { return new Change(this, () -> newest = next); }

    record Change(SwitchedValue<?> value, Runnable action) {}
}
