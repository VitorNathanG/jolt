package jolt.test;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** The tests of the module run every time, because this class depends on something that Jolt cannot see, such as a file. */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.TYPE)
public @interface EveryRun {}
