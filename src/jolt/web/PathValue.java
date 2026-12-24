package jolt.web;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Marks a controller parameter that receives the segment of the path at the parameter with this name. */
@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.CLASS)
public @interface PathValue {
    String value();
}
