package jolt.web.spi;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/** The path of a route. Each segment is a literal or, with the form {name}, a parameter. */
public final class RoutePath {
    /**
     * Of two paths that match the same request, the one with a literal at the first difference comes first. Unlike
     * {@link #equals}, it does not distinguish paths that differ only in the names of parameters.
     */
    public static final Comparator<RoutePath> BY_PRIORITY = RoutePath::compare;

    private record Segment(String text, boolean parameter) {
        static Segment of(String text) {
            return text.startsWith("{") && text.endsWith("}") ? new Segment(text.substring(1, text.length() - 1), true)
                    : new Segment(text, false);
        }

        /** An empty segment is no value. */
        boolean matches(String requested) { return parameter ? !requested.isEmpty() : text.equals(requested); }
    }

    private final String text;
    private final List<Segment> segments;

    private RoutePath(String text) {
        this.text = text;
        this.segments = Stream.of(text.substring(1).split("/", -1)).map(Segment::of).toList();
    }

    /** Requires a text that begins with a slash. Accepts every name of a parameter. */
    public static RoutePath of(String text) {
        if (!text.startsWith("/")) throw new IllegalArgumentException("the path of a route must begin with /: " + text);
        return new RoutePath(text);
    }

    /** The names of the parameters in the order of their segments. */
    public List<String> parameters() { return segments.stream().filter(Segment::parameter).map(Segment::text).toList(); }

    public List<String> literals() {
        return segments.stream().filter(segment -> !segment.parameter()).map(Segment::text).toList();
    }

    /** The texts of the parameters in their order if the decoded segments of a request match, and otherwise nothing. */
    public Optional<List<String>> match(List<String> requested) {
        if (requested.size() != segments.size()) return Optional.empty();
        List<String> values = new ArrayList<>();
        for (int index = 0; index < segments.size(); index++) {
            Segment segment = segments.get(index);
            if (!segment.matches(requested.get(index))) return Optional.empty();
            if (segment.parameter()) values.add(requested.get(index));
        }
        return Optional.of(values);
    }

    /** Why two owners cannot both have a route for the method if their paths match the same requests. */
    public static String duplicate(String method, RoutePath first, String firstOwner, RoutePath second, String secondOwner) {
        String start = "duplicate route " + method + " " + second + " in ";
        return first.equals(second) ? start + firstOwner + " and " + secondOwner
                : start + secondOwner + ", which matches the same requests as " + first + " in " + firstOwner;
    }

    private static int compare(RoutePath first, RoutePath second) {
        int common = Math.min(first.segments.size(), second.segments.size());
        for (int index = 0; index < common; index++) {
            Segment one = first.segments.get(index);
            Segment other = second.segments.get(index);
            int order = one.parameter() || other.parameter() ? Boolean.compare(one.parameter(), other.parameter())
                    : one.text().compareTo(other.text());
            if (order != 0) return order;
        }
        return Integer.compare(first.segments.size(), second.segments.size());
    }

    @Override public boolean equals(Object other) { return other instanceof RoutePath path && text.equals(path.text); }

    @Override public int hashCode() { return text.hashCode(); }

    @Override public String toString() { return text; }
}
