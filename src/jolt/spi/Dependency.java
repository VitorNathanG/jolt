package jolt.spi;

/** What one constructor parameter asks for. */
public sealed interface Dependency {
    /** The object of exactly this class. */
    record OnClass(Class<?> type) implements Dependency {}

    /**
     * The only object that implements an interface. The type is written with its type arguments and without
     * annotations, as in the declarations of the objects that implement it.
     */
    record OnInterface(String type) implements Dependency {}

    /** The same object as {@link OnInterface}, but itself instead of a reference to it. */
    record OnDirect(String type) implements Dependency {}

    /** All objects that implement an interface, which is written in the same way. There can be none. */
    record OnAll(String type) implements Dependency {}
}
