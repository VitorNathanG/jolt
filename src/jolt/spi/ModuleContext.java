package jolt.spi;

/** Typed link between generated module wiring and the stable runtime. */
@FunctionalInterface
public interface ModuleContext {
    /**
     * Declares an object by its name in the application. The factory creates it once all objects are declared and its
     * dependencies exist, or not at all if the object already exists.
     */
    void declare(String name, ObjectFactory factory);
}
