package jolt.web;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Immutable, case-insensitive, multi-value HTTP headers. */
public final class HttpHeaders {
    private static final HttpHeaders EMPTY = new HttpHeaders(Map.of());

    private final Map<String, Header> values;

    private HttpHeaders(Map<String, Header> values) { this.values = Map.copyOf(values); }

    public static HttpHeaders empty() { return EMPTY; }

    public static HttpHeaders copyOf(Map<String, ? extends List<String>> source) {
        if (source.isEmpty()) return empty();
        Map<String, Header> values = new LinkedHashMap<>();
        source.forEach((name, entries) -> {
            String key = key(name);
            Header previous = values.get(key);
            List<String> merged = new ArrayList<>(previous == null ? List.of() : previous.values());
            merged.addAll(entries);
            values.put(key, new Header(previous == null ? name : previous.name(), List.copyOf(merged)));
        });
        return new HttpHeaders(values);
    }

    public Optional<String> first(String name) {
        List<String> entries = all(name);
        return entries.isEmpty() ? Optional.empty() : Optional.of(entries.getFirst());
    }

    public List<String> all(String name) {
        Header header = values.get(key(name));
        return header == null ? List.of() : header.values();
    }

    public HttpHeaders set(String name, String value) {
        Map<String, Header> copy = new LinkedHashMap<>(values);
        copy.put(key(name), new Header(name, List.of(Objects.requireNonNull(value, "value"))));
        return new HttpHeaders(copy);
    }

    public HttpHeaders add(String name, String value) {
        String key = key(name);
        Map<String, Header> copy = new LinkedHashMap<>(values);
        Header previous = copy.get(key);
        List<String> entries = new ArrayList<>(previous == null ? List.of() : previous.values());
        entries.add(Objects.requireNonNull(value, "value"));
        copy.put(key, new Header(previous == null ? name : previous.name(), List.copyOf(entries)));
        return new HttpHeaders(copy);
    }

    public Map<String, List<String>> asMap() {
        Map<String, List<String>> copy = new LinkedHashMap<>();
        values.values().forEach(header -> copy.put(header.name(), header.values()));
        return Map.copyOf(copy);
    }

    /** Whether a header can have the name. A cookie can have the same names. */
    public static boolean isName(String text) {
        return !text.isEmpty() && text.chars().allMatch(HttpHeaders::tokenCharacter);
    }

    private static String key(String name) {
        return Objects.requireNonNull(name, "name").toLowerCase(Locale.ROOT);
    }

    private record Header(String name, List<String> values) {
        private Header {
            validateName(name);
            values = List.copyOf(values);
            values.forEach(HttpHeaders::validateValue);
        }
    }

    private static void validateName(String name) {
        if (!isName(name)) throw new IllegalArgumentException("invalid HTTP header name: " + name);
    }

    private static boolean tokenCharacter(int character) {
        return character >= 'a' && character <= 'z'
                || character >= 'A' && character <= 'Z'
                || character >= '0' && character <= '9'
                || "!#$%&'*+-.^_`|~".indexOf(character) >= 0;
    }

    private static void validateValue(String value) {
        Objects.requireNonNull(value, "header value");
        if (value.chars().anyMatch(character -> character < 0x20 && character != '\t' || character == 0x7f))
            throw new IllegalArgumentException("HTTP header values must not contain control characters");
    }
}
