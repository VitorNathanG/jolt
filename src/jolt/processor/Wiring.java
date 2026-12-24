package jolt.processor;

/** What the generated class of a module contains to create its objects. */
public enum Wiring {
    /** Declarations for a container, with references whose targets a reload can change. */
    DEVELOPMENT,
    /** One method for each object, which receives the objects that it depends on. */
    RELEASE
}
