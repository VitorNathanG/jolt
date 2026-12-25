package jolt.api;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a public static method that opens a resource, such as an HTTP client or an executor. Its result is a class or
 * interface of the JDK or a library, or a {@code jolt.cache.Cache}. Constructors can ask for the object by this type. The
 * parameters are records with {@link Config}. In development, the object survives reloads until the compiled code of the
 * source file with the method, of these records or of the enums in them changes, one of their settings changes, or the module
 * of a class that its type arguments name is recreated. Jolt closes it if it implements {@link AutoCloseable}, so each call
 * must then open a new one.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.CLASS)
public @interface Provides {}
