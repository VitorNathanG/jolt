package jolt.test;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Names a JSON file in {@code src/test/resources}, in the directory for the package of the class that declares the method. The test runs once
 * for each element of the array in it.
 */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface JsonCases {
    String value();
}
