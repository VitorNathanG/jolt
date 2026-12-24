package jolt.spi;

/** Typed link between generated module wiring and the stable runtime. */
@FunctionalInterface
public interface ModuleContext {
    /** Declares an object that the factory creates once all objects are declared and its dependencies exist. */
    <T> void declare(Class<T> type, ObjectFactory<T> factory);
}
