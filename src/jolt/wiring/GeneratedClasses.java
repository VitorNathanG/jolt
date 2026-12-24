package jolt.wiring;

import java.lang.classfile.ClassBuilder;
import java.lang.classfile.ClassFile;
import java.lang.constant.ClassDesc;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Class files by the binary names of their classes. Where paths of a method join, a local variable must have the same class on all of
 * them, or null, because the classes of the application cannot be loaded to find a common one.
 */
final class GeneratedClasses {
    /** The content of a class needs more than the format of class files allows. */
    static final class LimitException extends RuntimeException {
        private LimitException(String type, IllegalArgumentException cause) {
            super("cannot generate " + type + ": " + cause.getMessage(), cause);
        }
    }

    private final Map<String, byte[]> classes = new LinkedHashMap<>();

    void add(String name, Consumer<ClassBuilder> content) {
        try {
            classes.put(name, ClassFile.of().build(ClassDesc.of(name), content));
        } catch (IllegalArgumentException e) {
            throw new LimitException(name, e);
        }
    }

    Map<String, byte[]> byName() { return classes; }
}
