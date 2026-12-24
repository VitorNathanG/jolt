package jolt.web;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Marks a controller parameter that receives the first value of the cookie with this name, without decoding it. */
@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.CLASS)
public @interface CookieValue {
    String value();
}
