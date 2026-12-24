package jolt.launch;

/** Receives the objects of an application right after their creation. */
public interface CreatedObjects {
    /** Adds an object whose name is that of its class. */
    void add(Object object);

    /** Adds the result of a method, whose name is not that of its class. */
    void add(String name, Object resource);
}
