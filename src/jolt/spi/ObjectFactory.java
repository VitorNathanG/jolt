package jolt.spi;

/** Constructor call of one service or controller, which may declare any exception. */
@FunctionalInterface
public interface ObjectFactory<T> {
    T create(Dependencies dependencies) throws Throwable;
}
