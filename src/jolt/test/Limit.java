package jolt.test;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** The longest time for a test with its setups, teardowns and extensions. */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface Limit {
    int seconds();
}
