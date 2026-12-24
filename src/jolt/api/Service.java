package jolt.api;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Marks an application singleton that Jolt constructs. */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.CLASS)
public @interface Service {}
