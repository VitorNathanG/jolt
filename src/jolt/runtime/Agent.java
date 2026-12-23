package jolt.runtime;

import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.util.List;

/**
 * Tier-1 hot swap: {@code Instrumentation.redefineClasses}.
 *
 * The JVM only permits redefinition when member signatures are unchanged —
 * which is exactly the compiler's "api_hash unchanged" classification, so
 * the fast path is taken precisely when the JVM guarantees it is safe.
 */
public final class Agent {

    private static volatile Instrumentation inst;

    public static void premain(String args, Instrumentation i) { inst = i; }

    public static boolean available() {
        return inst != null && inst.isRedefineClassesSupported();
    }

    public static void redefine(List<ClassDefinition> defs) throws Exception {
        inst.redefineClasses(defs.toArray(new ClassDefinition[0]));
    }

    private Agent() {}
}
