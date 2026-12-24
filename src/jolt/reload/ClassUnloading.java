package jolt.reload;

import java.lang.classfile.ClassFile;
import java.lang.constant.ClassDesc;
import java.lang.ref.WeakReference;

/** Asks the JVM for a collection and finds out whether it frees classloaders, which options of the JVM can prevent. */
final class ClassUnloading {
    private static final class Witness extends ClassLoader {
        Witness() {
            super(null);
            byte[] type = ClassFile.of().build(ClassDesc.of("Witness"), _ -> {});
            defineClass("Witness", type, 0, type.length);
        }
    }

    private ClassUnloading() {}

    /** Returns whether an unreachable classloader with a class was freed. */
    static boolean request() {
        WeakReference<ClassLoader> witness = unreachable();
        System.gc();
        return witness.refersTo(null);
    }

    /** A separate method, because its local variables could keep the classloader reachable. */
    private static WeakReference<ClassLoader> unreachable() { return new WeakReference<>(new Witness()); }
}
