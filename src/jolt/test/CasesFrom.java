package jolt.test;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Names a static method of the test class without parameters. The test runs once for each element of the List that it returns. */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface CasesFrom {
    String value();
}
