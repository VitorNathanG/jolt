package jolt.spi;

import java.util.function.Function;

/** Creates configuration records for generated code, and collects what is wrong with them. */
public interface Settings {
    /**
     * Reads every setting of a record, and then calls the constructor with their values in order. Returns null if a value
     * is missing or invalid, in which case the constructor is not called, or if the constructor fails.
     *
     * @param type the {@link Class#getName} of the record
     */
    Object create(String prefix, String type, Setting[] settings, Function<Object[], Object> constructor);

    /** Must be called after the last record and before any other object is created. Fails if there was an error. */
    void failIfInvalid();
}
