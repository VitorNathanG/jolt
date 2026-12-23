package jolt.api;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Asks for the object that implements the interface of a constructor parameter instead of a reference to it. A reload that
 * recreates that object also recreates the module of the parameter and the modules that depend on it.
 */
@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.SOURCE)
public @interface Direct {}
