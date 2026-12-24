package jolt.spi;

import java.util.List;

/** The objects of a complete application, from which a component such as the web router builds its view. */
@FunctionalInterface
public interface ApplicationObjects {
    /** The objects of a type, in the order of their modules and, within a module, of their declarations. */
    <T> List<T> implementing(Class<T> type);
}
