package jolt.test;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** A static method that runs once after the tests of its class, also after a failure. */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface AfterAll {}
