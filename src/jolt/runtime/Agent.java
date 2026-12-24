package jolt.runtime;

import java.io.IOException;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarFile;

/**
 * What only an agent can do: replace methods with {@code Instrumentation.redefineClasses}, and extend the class path.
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

    public static boolean isActive() { return inst != null; }

    /** Adds a JAR to the class path of this JVM. Fails without the agent. */
    public static void addToClassPath(Path jar) throws IOException {
        // The JVM opens the file again by its name.
        try (JarFile file = new JarFile(jar.toFile())) {
            inst.appendToSystemClassLoaderSearch(file);
        }
    }

    private Agent() {}
}
