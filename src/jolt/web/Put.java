package jolt.web;

import java.lang.annotation.ElementType;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Maps a controller method to an HTTP PUT path. */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.SOURCE)
@Repeatable(Put.Routes.class)
public @interface Put {
    String value();

    @Target(ElementType.METHOD)
    @Retention(RetentionPolicy.SOURCE)
    @interface Routes { Put[] value(); }
}
