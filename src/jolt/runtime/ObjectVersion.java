package jolt.runtime;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * One set of objects with the implementations behind their references and lists. A request belongs to the version in which
 * it started, also after a reload published another. Versions do not refer to each other, so an earlier one is only
 * reachable while something uses it.
 */
final class ObjectVersion {
    private static final ScopedValue<ObjectVersion> OF_REQUEST = ScopedValue.newInstance();

    /** What the values were until the next version, or null while this is the current one. It never changes afterwards. */
    private volatile Map<SwitchedValue<?>, Object> previousValues;

    /** Calls the action, which reads the values of this version in the thread of the caller, but in no other. */
    <R, X extends Throwable> R call(ScopedValue.CallableOp<? extends R, X> action) throws X {
        return ScopedValue.where(OF_REQUEST, this).<R, X>call(action);
    }

    /**
     * Keeps the values for the requests of this version and makes the changes that lead to the next one. They must contain
     * every value of the preserved objects, also if it stays the same, because a later version can change it while a request
     * still uses this one.
     */
    void retire(List<SwitchedValue.Change> changes) {
        Map<SwitchedValue<?>, Object> values = new HashMap<>();
        for (SwitchedValue.Change change : changes) values.put(change.value(), change.value().newest());
        // A request that reads a changed value must find the previous one.
        previousValues = values;
        for (SwitchedValue.Change change : changes) change.action().run();
    }

    /**
     * The value for the running request, or the newest one outside of a request. The newest must be read before the call: if
     * it is already changed, the version is retired.
     */
    @SuppressWarnings("unchecked")
    static <T> T select(SwitchedValue<T> value, T newest) {
        if (!OF_REQUEST.isBound()) return newest;
        Map<SwitchedValue<?>, Object> previous = OF_REQUEST.get().previousValues;
        return previous == null ? newest : (T) previous.getOrDefault(value, newest);
    }
}
