package jolt.lifecycle;

/** Distinguishes and describes what application code throws. */
public final class Failures {
    private Failures() {}

    /** Whether the JVM cannot be relied on afterwards. A stack overflow only ends the calls that caused it. */
    public static boolean isFatal(Throwable failure) {
        return failure instanceof VirtualMachineError && !(failure instanceof StackOverflowError);
    }

    /** The class name replaces the description of an application exception that fails to describe itself. */
    public static String describe(Throwable failure) {
        try {
            return failure.toString();
        } catch (Throwable broken) {
            if (isFatal(broken)) throw broken;
            return failure.getClass().getName();
        }
    }
}
