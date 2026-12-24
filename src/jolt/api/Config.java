package jolt.api;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a public record that Jolt creates from the configuration before all other objects. Each component has the setting
 * whose key is the prefix, a dot and the name of the component. The first of these sources that has it counts, also with an
 * empty text: the system property with the key, the environment variable, the configuration file, and {@link Default}.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.CLASS)
public @interface Config {
    /** The prefix of the keys: one or more Java identifiers without $ and _, joined by dots. */
    String value();
}
