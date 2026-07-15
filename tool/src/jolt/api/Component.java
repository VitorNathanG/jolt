package jolt.api;

/**
 * Contract between the framework and reloadable modules.
 *
 * A module participates in the runtime by providing a class named
 * {@code <module>.Main} implementing this interface. The framework
 * instantiates it whenever the module's layer is (re)built, registers it
 * in the {@link Registry} under the module name, and then calls
 * {@link #init(Registry)} in topological (dependency) order.
 *
 * This interface lives in the stable framework layer: it is loaded by the
 * system classloader and therefore keeps a single identity across every
 * module reload.
 */
public interface Component {

    /** Called once after construction; look up lower-layer components here. */
    default void init(Registry registry) {}

    /**
     * Called periodically on the top-most module (the sink of the DAG).
     * Return a line to print, or null for silence.
     */
    default String tick(Registry registry) { return null; }
}
