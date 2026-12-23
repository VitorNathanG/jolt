package jolt.api;

import java.lang.annotation.ElementType;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Maps a controller method to an HTTP POST path. */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.SOURCE)
@Repeatable(Post.Routes.class)
public @interface Post {
    String value();

    @Target(ElementType.METHOD)
    @Retention(RetentionPolicy.SOURCE)
    @interface Routes { Post[] value(); }
}
