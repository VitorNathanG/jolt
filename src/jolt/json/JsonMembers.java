package jolt.json;

import java.util.BitSet;
import java.util.HashSet;
import java.util.Set;

/** Reads the members of one object in any order for generated code, and ignores those that the record does not have. */
public final class JsonMembers {
    private final JsonInput in;
    private final JsonRecord record;
    private final BitSet found;
    private boolean first;
    private int expected;
    private Set<String> ignored;

    JsonMembers(JsonInput in, JsonRecord record, long found) {
        this.in = in;
        this.record = record;
        this.found = BitSet.valueOf(new long[] {found});
        this.first = found == 0;
        this.expected = this.found.length();
    }

    /** The index of the next member, whose value must be read before the next call, or -1 after the end of the object. */
    public int next() {
        if (expected < record.size() && !found.get(expected) && in.passed(record, expected, first)) return found(expected);
        while (in.hasNext(first, '}')) {
            first = false;
            String name = in.name();
            int member = record.indexOf(name, expected);
            if (member >= 0 ? found.get(member) : !ignore(name)) throw in.repeatedName();
            in.passColon();
            if (member < 0) {
                in.value();
                continue;
            }
            return found(member);
        }
        String missing = record.firstMissing(found);
        if (missing != null) throw in.failureAtEnd("the member " + missing + " is missing");
        return -1;
    }

    private int found(int member) {
        first = false;
        found.set(member);
        expected = member + 1;
        return member;
    }

    private boolean ignore(String name) {
        if (ignored == null) ignored = new HashSet<>();
        return ignored.add(name);
    }
}
