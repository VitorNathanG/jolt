package jolt.spi;

import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

/** Gives a factory the declared dependencies of the object that it creates. */
public interface Dependencies {
    /** What the factory of a configuration record needs, which has no other dependencies. */
    Settings settings();

    <T> T require(Class<T> type);

    /** Returns the resource with a generic class. The caller must use the type that the text names. */
    <T> T resource(String type);

    /**
     * Returns a supplier of the current implementation of an interface, which can change after a reload. The caller must
     * use the type that the text names.
     */
    <T> Supplier<T> reference(String type);

    /** Returns the implementation of an interface itself. The caller must use the type that the text names. */
    <T> T implementation(String type);

    /**
     * Returns an unmodifiable list with a reference to each implementation of an interface, ordered by name. Its
     * content can change after a reload. The factory makes a reference that calls the given supplier, and is also used
     * for implementations that later reloads add. The caller must use the type that the text names.
     */
    <T> List<T> references(String type, Function<Supplier<T>, T> factory);
}
