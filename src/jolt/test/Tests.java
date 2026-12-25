package jolt.test;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** A method without parameters that returns a List of tests with their names. They run between one setup and one teardown. */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface Tests {}
