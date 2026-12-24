package jolt.model;

import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Joins texts so that different sequences have different results, for the comparison of two versions of the wiring. */
public final class WiringText {
    private WiringText() {}

    public static String part(String value) { return value.length() + ":" + value; }

    /** One part that contains the values. */
    public static String parts(Stream<String> values) {
        return part(values.map(WiringText::part).collect(Collectors.joining()));
    }
}
