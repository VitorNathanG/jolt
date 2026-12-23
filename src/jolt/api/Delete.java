package jolt.api;

import java.lang.annotation.ElementType;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Maps a controller method to an HTTP DELETE path. */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.SOURCE)
@Repeatable(Delete.Routes.class)
public @interface Delete {
    String value();

    @Target(ElementType.METHOD)
    @Retention(RetentionPolicy.SOURCE)
    @interface Routes { Delete[] value(); }
}
