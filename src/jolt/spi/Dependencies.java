package jolt.spi;

import java.util.function.Supplier;

/** Gives a factory the declared dependencies of the object that it creates. */
public interface Dependencies {
    <T> T require(Class<T> type);

    /**
     * Returns a supplier of the current implementation of an interface, which can change after a reload. The caller must
     * use the type that the text names.
     */
    <T> Supplier<T> reference(String type);
}
