package jolt.api;

import java.lang.annotation.ElementType;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Maps a controller method to an HTTP PATCH path. */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.SOURCE)
@Repeatable(Patch.Routes.class)
public @interface Patch {
    String value();

    @Target(ElementType.METHOD)
    @Retention(RetentionPolicy.SOURCE)
    @interface Routes { Patch[] value(); }
}
