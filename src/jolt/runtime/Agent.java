package jolt.runtime;

import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.util.List;

/**
 * Tier-1 hot swap: {@code Instrumentation.redefineClasses}.
 *
 * The JVM only permits redefinition when a class keeps its members and
 * hierarchy, and it neither reruns initializers nor updates constants inlined
 * elsewhere. Callers must first establish that a change is compatible.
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
