package jolt.processor;

import java.lang.classfile.ClassBuilder;
import java.lang.classfile.ClassFile;
import java.lang.constant.ClassDesc;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

/** Class files by the binary names of their classes. They have no branches, so they need no stack maps. */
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
