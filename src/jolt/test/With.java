package jolt.test;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** The extensions around each test of a class. The first one is the outermost. */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.TYPE)
public @interface With {
    Class<? extends TestExtension>[] value();
}
