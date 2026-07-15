package jolt.api;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The framework-owned rendezvous point.
 *
 * All cross-layer references flow through here, which is what makes the
 * drop-and-rebuild model sound: when a layer is dropped, its entry is
 * evicted, so no surviving structure can retain an instance of dead code.
 * Re-registration happens naturally when the rebuilt layer's components
 * are constructed again.
 */
public final class Registry {

    private final ConcurrentHashMap<String, Object> components = new ConcurrentHashMap<>();

    public Object get(String module) {
        Object c = components.get(module);
        if (c == null) throw new IllegalStateException("no component registered for module '" + module + "'");
        return c;
    }

    public void put(String module, Object component) { components.put(module, component); }

    /** Called by the framework when a layer is dropped. */
    public void evict(String module) { components.remove(module); }

    public Set<String> names() { return Set.copyOf(components.keySet()); }
}
