package jolt.test;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** An inner class with tests of its own, which use an object of the class around it. */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.TYPE)
public @interface Nested {}
