package jolt.test;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** A test, which gets a new object of its class. The text is its name in the report; without one, it has that of the method. */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface Test {
    String value() default "";
}
