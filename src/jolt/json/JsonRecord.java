package jolt.json;

import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/** The members of a record for generated code, by their indexes. */
public final class JsonRecord {
    private final String[] names;
    private final byte[][] starts;
    private final BitSet required = new BitSet();
    private final Map<String, Integer> indexes = new HashMap<>();
    /** What each member has if it is missing. */
    private final Object[] defaults;

    /** Follows the name of an optional member. No name in a class file can contain it. */
    public static final String OPTIONAL = "/";
    /** Is between two names. No name in a class file can contain it. */
    public static final String SEPARATOR = ";";

    /** Gets the names of the components in one text. */
    public JsonRecord(String components) {
        names = components.isEmpty() ? new String[0] : components.split(SEPARATOR);
        starts = new byte[names.length][];
        defaults = new Object[names.length];
        for (int index = 0; index < names.length; index++) {
            if (names[index].endsWith(OPTIONAL)) {
                names[index] = names[index].substring(0, names[index].length() - 1);
                defaults[index] = Optional.empty();
            } else required.set(index);
            starts[index] = startOf(names[index]);
            indexes.put(names[index], index);
        }
    }

    /** The comma, the name and the colon with which a member begins. The first one of an object begins without the comma. */
    public static byte[] startOf(String name) {
        JsonOutput out = new JsonOutput(name.length() + 4);
        out.name(name);
        return out.toBytes();
    }

    byte[] startOf(int member) { return starts[member]; }

    int size() { return names.length; }

    /** A new array for the values of all members, in which the optional ones are empty. */
    public Object[] values() { return Arrays.copyOf(defaults, defaults.length); }

    /** The index of a member, or -1. Compares the expected one first. */
    int indexOf(String name, int expected) {
        if (expected < names.length && names[expected].equals(name)) return expected;
        return indexes.getOrDefault(name, -1);
    }

    /** The name of the first member that is missing, or null. */
    String firstMissing(BitSet found) {
        for (int index = required.nextSetBit(0); index >= 0; index = required.nextSetBit(index + 1))
            if (!found.get(index)) return names[index];
        return null;
    }

    /** Adds the member to the place of a mistake, unless it is negative. */
    public JsonException at(JsonException mistake, int member) {
        return member < 0 ? mistake : mistake.within("." + names[member]);
    }

    /** Like the other method, for a value that cannot be written. */
    public JsonWriteException at(JsonWriteException failure, int member) { return failure.within("." + names[member]); }

    /** A place without the dot before the name of an outermost member. The one of a map has no name. */
    static String withoutDot(String path) { return path.startsWith(".") && !path.startsWith(".*") ? path.substring(1) : path; }
}
