package jolt.spi;

import java.util.List;

/** Typed link between generated module wiring and the stable runtime. */
@FunctionalInterface
public interface ModuleContext {
    /**
     * Declares an object that the factory creates once all objects are declared and its dependencies exist.
     *
     * @param origin the application class for which the object is generated, or the type itself, which errors about
     *     missing classes name
     * @param interfaces those by which other objects can ask for this one, written as in {@link Dependency.OnInterface}
     */
    <T> void declare(Class<?> origin, Class<T> type, List<String> interfaces, List<Dependency> dependencies,
                     ObjectFactory<T> factory);
}
