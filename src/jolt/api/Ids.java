package jolt.api;

/** Short instance identities, so the demo output makes object survival visible. */
public final class Ids {
    private Ids() {}

    public static String shortId(Object o) {
        return String.format("%04x", System.identityHashCode(o) & 0xFFFF);
    }
}
