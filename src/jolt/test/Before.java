package jolt.test;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Runs before each test. Those of a superclass and of the class around a nested one run first. */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface Before {}
