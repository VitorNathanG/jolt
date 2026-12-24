package jolt.spi;

/** Constructor call of one object, which may declare any exception. */
@FunctionalInterface
public interface ObjectFactory<T> {
    T create(Dependencies dependencies) throws Throwable;
}
