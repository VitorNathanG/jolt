package jolt.spi;

/** Creation of one object, which may declare any exception. */
@FunctionalInterface
public interface ObjectFactory {
    Object create(Dependencies dependencies) throws Throwable;
}
