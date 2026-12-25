package jolt.test;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Names a JSON file in the directory of the test class. The test runs once for each element of the array in it. */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface JsonCases {
    String value();
}
