package jolt.compile;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import jolt.json.Json;
import jolt.json.JsonCodec;
import jolt.json.JsonException;
import jolt.json.JsonNumber;
import jolt.json.JsonObject;
import jolt.json.JsonValue;
import jolt.json.JsonWriteException;
import jolt.library.LibraryBuilder;
import jolt.library.LibraryBuilder.Library;
import jolt.model.ModuleModel;
import jolt.source.ModuleFiles;
import jolt.source.SourceFile;
import jolt.source.SourceModule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** The code that Jolt generates to read and write the types of an application as JSON. */
class JsonCodecTest {
    private static final Path SUITE = Path.of("test/json-test-suite");
    private static final String POSSIBLE = "possible are records, enums, String, boolean, int, long, double, BigDecimal, UUID, URI,"
            + " Duration, Instant, LocalDate, JsonValue, List<X>, Map<String, X>, and Optional<X> for a component";
    private static final String ALL_TYPES = """
            public record All(String text, boolean flag, int small, long large, double real, Boolean flagObject, Integer smallObject,
                Long largeObject, Double realObject, BigDecimal decimal, UUID id, URI address, Duration delay, Instant time,
                LocalDate date, Color color, List<Point> points, Map<String, List<Integer>> groups, JsonValue any,
                Optional<Point> point, Page<Point> page, Page<Optional<String>> note, int aNameWithSixteenOrMoreCharacters) {}
            public record Point(int x, int y) {}
            public record Page<T>(T value) {
                /** Is more specific for a page with an Optional, but not the constructor of the components. */
                @SuppressWarnings("unchecked") public Page(Optional<String> other) { this((T) (Object) "wrong"); }
            }
            public enum Color { RED, dark_blue { @Override public String toString() { return "other"; } } }
            """;
    /** The members of a text for it, in the order of the components. */
    private static final List<String> ALL_MEMBERS = List.of("\"text\":\"a\u00E9\\n\uD83D\uDE00\"", "\"flag\":true", "\"small\":-2147483648",
            "\"large\":9223372036854775807", "\"real\":-0.1", "\"flagObject\":false", "\"smallObject\":7", "\"largeObject\":-9223372036854775808",
            "\"realObject\":1.0E100", "\"decimal\":12.340", "\"id\":\"123e4567-e89b-12d3-a456-426614174000\"",
            "\"address\":\"https://example.com/a?b=c\"", "\"delay\":\"PT1.5S\"", "\"time\":\"2026-01-31T12:00:00Z\"",
            "\"date\":\"2026-01-31\"", "\"color\":\"dark_blue\"", "\"points\":[{\"x\":1,\"y\":2},{\"x\":3,\"y\":4}]",
            "\"groups\":{\"b\":[1,2,3],\"\":[],\"a\":[4]}", "\"any\":{\"z\":[null,1e2],\"y\":\"\"}", "\"point\":{\"x\":5,\"y\":6}",
            "\"page\":{\"value\":{\"x\":7,\"y\":8}}", "\"note\":{\"value\":\"n\"}", "\"aNameWithSixteenOrMoreCharacters\":9");

    @TempDir
    private Path directory;
    private Path output;
    private List<Path> libraries = List.of();

    @Test
    void recordHasItsValuesInAnyOrderAndWithWhiteSpace() throws Exception {
        JsonCodec<Object> codec = codec("All", ALL_TYPES);
        String text = object(ALL_MEMBERS);
        Object value = codec.read(text);

        assertEquals("All[text=a\u00E9\n\uD83D\uDE00, flag=true, small=-2147483648, large=9223372036854775807, real=-0.1, flagObject=false,"
                + " smallObject=7, largeObject=-9223372036854775808, realObject=1.0E100, decimal=12.340, id=123e4567-e89b-12d3-a456-426614174000,"
                + " address=https://example.com/a?b=c, delay=PT1.5S, time=2026-01-31T12:00:00Z, date=2026-01-31, color=other,"
                + " points=[Point[x=1, y=2], Point[x=3, y=4]], groups={b=[1, 2, 3], =[], a=[4]}, any="
                + Json.parse("{\"z\":[null,1e2],\"y\":\"\"}") + ", point=Optional[Point[x=5, y=6]],"
                + " page=Page[value=Point[x=7, y=8]], note=Page[value=Optional[n]], aNameWithSixteenOrMoreCharacters=9]",
                value.toString());
        assertEquals(text, codec.write(value));
        assertArrayEquals(text.getBytes(StandardCharsets.UTF_8), codec.writeUtf8(value));
        assertRead(value, codec, text);
        assertRead(value, codec, withSpace(text));
        for (int distance = 1; distance < ALL_MEMBERS.size(); distance++) {
            List<String> members = new ArrayList<>(ALL_MEMBERS);
            Collections.rotate(members, distance);
            assertRead(value, codec, object(members));
            Collections.reverse(members);
            assertRead(value, codec, object(members));
        }
        assertEquals(value, codec.read(text.replace("123e4567-e89b", "123E4567-E89B")));
    }

    private static void assertRead(Object value, JsonCodec<Object> codec, String text) {
        assertEquals(value, codec.read(text));
        assertEquals(value, codec.read(text.getBytes(StandardCharsets.UTF_8)));
    }

    /** Adds white space around each token that is not in a string. No string of the text has an escaped quote. */
    private static String withSpace(String text) {
        String[] parts = text.split("\"", -1);
        for (int index = 0; index < parts.length; index += 2) parts[index] = parts[index].replaceAll("[{}\\[\\]:,]", " $0\n\t");
        return String.join("\"", parts).strip();
    }

    @Test
    void incompleteTextIsRejectedAtItsEnd() throws Exception {
        JsonCodec<Object> codec = codec("All", ALL_TYPES);
        for (String text : List.of(object(ALL_MEMBERS), object(ALL_MEMBERS.reversed()), withSpace(object(ALL_MEMBERS))))
            for (int end = 0; end < text.length(); end++) {
                String prefix = text.substring(0, end);
                String place = "line " + (prefix.chars().filter(unit -> unit == '\n').count() + 1) + ", column "
                        + (end - prefix.lastIndexOf('\n'));
                JsonException mistake = assertThrows(JsonException.class, () -> codec.read(prefix), prefix);
                assertTrue(mistake.getMessage().matches(place + "[,:].*"), () -> prefix + ": " + mistake.getMessage());
                if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) continue;
                assertMistake(mistake.getMessage(), () -> codec.read(prefix.getBytes(StandardCharsets.UTF_8)));
            }
    }

    @Test
    void missingAndIgnoredMembersAreFound() throws Exception {
        JsonCodec<Object> codec = codec("All", ALL_TYPES);
        Object value = codec.read(object(ALL_MEMBERS));

        for (int index = 0; index < ALL_MEMBERS.size(); index++) {
            String member = ALL_MEMBERS.get(index);
            String name = member.substring(1, member.indexOf('"', 1));
            List<String> members = new ArrayList<>(ALL_MEMBERS);
            members.set(index, "\"ignored\":[{\"" + name + "\":0}]");
            String text = object(members);
            if (name.equals("point")) assertEquals(text.replace(member, ""), text);
            else assertMistake("line 1, column " + text.length() + ": the member " + name + " is missing", () -> codec.read(text));
            members.add(index, member);
            assertEquals(value, codec.read(object(members)));
            members.add(member);
            String repeated = object(members);
            assertMistake("line 1, column " + (repeated.length() - member.length()) + ": a name occurs twice in an object",
                    () -> codec.read(repeated));
        }
    }

    /** Optional members at the start of a record change where the first comma must be. */
    @Test
    void optionalMembersCanBeMissing() throws Exception {
        JsonCodec<Object> codec = codec("R", """
                public record R(Optional<String> a, Optional<Integer> anotherNameThatIsLong, int c, Optional<JsonValue> d) {}
                """);
        Map<String, String> texts = Map.of(
                "{\"c\":1}", "R[a=Optional.empty, anotherNameThatIsLong=Optional.empty, c=1, d=Optional.empty]",
                "{\"a\":\"\",\"c\":1}", "R[a=Optional[], anotherNameThatIsLong=Optional.empty, c=1, d=Optional.empty]",
                "{\"anotherNameThatIsLong\":2,\"c\":1}",
                "R[a=Optional.empty, anotherNameThatIsLong=Optional[2], c=1, d=Optional.empty]",
                "{\"a\":\"\",\"anotherNameThatIsLong\":2,\"c\":1,\"d\":true}",
                "R[a=Optional[], anotherNameThatIsLong=Optional[2], c=1, d=Optional[JsonBoolean[value=true]]]");

        texts.forEach((text, value) -> {
            assertEquals(value, codec.read(text).toString());
            assertEquals(text, codec.write(codec.read(text)));
        });
        assertEquals(codec.read("{\"c\":1}"), codec.read("{\"a\":null,\"anotherNameThatIsLong\":null,\"c\":1,\"d\":null}"));
        assertMistake("line 1, column 2: expected a name or }", () -> codec.read("{,\"c\":1}"));
        assertMistake("line 1, column 2: expected a name or }", () -> codec.read("{,\"anotherNameThatIsLong\":1,\"c\":1}"));
        assertMistake("line 1, column 8: expected a name", () -> codec.read("{\"c\":1,}"));
        assertMistake("line 1, column 8: the member c is missing", () -> codec.read("{\"a\":\"\"}"));
    }

    /** Types, texts and the expected messages. */
    private static final List<String> MISTAKES = List.of(
            "String           | 1                    | line 1, column 1: expected a string",
            "String           | x                    | line 1, column 1: expected a value",
            "String           | \"a\" 1              | line 1, column 5: expected the end of the text",
            "Integer          | \"1\"                | line 1, column 1: expected a number",
            "Integer          | 2147483648           | line 1, column 1: expected an int",
            "Integer          | -2147483649          | line 1, column 1: expected an int",
            "Integer          | 1.5                  | line 1, column 1: expected an int",
            "Integer          | 01                   | line 1, column 2: expected the end of the text",
            "Integer          | 1.                   | line 1, column 3: expected a digit",
            "Integer          | -                    | line 1, column 2: expected a digit",
            "Long             | 9223372036854775808  | line 1, column 1: expected a long",
            "Long             | -9223372036854775809 | line 1, column 1: expected a long",
            "Double           | 1e400                | line 1, column 1: expected a double",
            "Double           | null                 | line 1, column 1: expected a number",
            "Boolean          | 0                    | line 1, column 1: expected true or false",
            "Boolean          | truE                 | line 1, column 4: expected true",
            "BigDecimal       | 1e1001               | line 1, column 1: expected a number with at most 900 digits and a scale from -1000 to 1000",
            "List<UUID>       | [ \"1-1-1-1-1\"]    | line 1, column 3, [0]: expected a UUID",
            "JsonValue        | \uFEFF1              | line 1, column 1: a byte order mark is not allowed",
            "URI              | \"a b\"              | line 1, column 1: expected a URI",
            "Duration         | \"1s\"               | line 1, column 1: expected a duration such as PT1.5S",
            "Instant          | \"2026-01-31\"       | line 1, column 1: expected a time such as 2026-01-31T12:00:00Z",
            "LocalDate        | \"2026-02-30\"       | line 1, column 1: expected a date such as 2026-01-31",
            "List<Color>      | [ \"red\"]          | line 1, column 3, [0]: expected one of the allowed names",
            "Color            | \"red                | line 1, column 5: expected a closing quote",
            "List<Integer>    | {}                   | line 1, column 1: expected an array",
            "List<Integer>    | [,                   | line 1, column 2, [0]: expected a value or ]",
            "List<Integer>    | [null]               | line 1, column 2, [0]: expected a number",
            "Map<String, Integer> | [                | line 1, column 1: expected an object",
            "Map<String, Integer> | {\"secret\":{}}  | line 1, column 11, .*: expected a number",
            "Map<String, Integer> | {\"a\":1,\"a\":2} | line 1, column 8: a name occurs twice in an object",
            "Item             | []                   | line 1, column 1: expected an object",
            "Item             | null                 | line 1, column 1: expected an object",
            "Item             | {\"name\":null}      | line 1, column 9, name: expected a string",
            "Item             | {\"parts\":[{\"name\":\"a\"}],\"name\":\"b\"} | line 1, column 22, parts[0]: the member parts is missing",
            "Item             | {\"name\":\"a\",\"parts\":[{\"name\":\"b\",\"parts\":[7]}]} "
                    + "| line 1, column 43, parts[0].parts[0]: expected an object",
            "Item             | {\"parts\":[{\"parts\":[],\"name\":1}]} | line 1, column 30, parts[0].name: expected a string",
            "Item             | {\"name\":\"a\",\"x\":[1,}] | line 1, column 20: expected a value",
            "Item             | {\"name\":\"a\",\"x\":1,\"x\":2} | line 1, column 19: a name occurs twice in an object",
            "Item             | {\"name\":\"a\",\"n\\u0061me\":\"b\"} | line 1, column 13: a name occurs twice in an object",
            "Item             | {\"name\":\"a\";       | line 1, column 12: expected a comma or }",
            "Item             | {\"name\" \"a\"       | line 1, column 9: expected a colon",
            "Page<JsonValue>  | {\"value\":{\"a\":[1,]}} | line 1, column 18, value: expected a value",
            "Page<Map<String, Item>> | {\"value\":{\"a\":{}}} | line 1, column 16, value.*: the member name is missing",
            "Page<Rejecting>  | {\"value\":{\"kind\":0}} | line 1, column 10, value: the values are not allowed",
            "Page<Rejecting>  | {\"value\":{\"kind\":1}} | line 1, column 10, value: the values are not allowed",
            "Page<Rejecting>  | {\"value\": { \"kind\":2}} | line 1, column 11, value: the values are not allowed");

    @Test
    void firstMistakeIsReportedWithItsPlace() throws Exception {
        String declarations = """
                public enum Color { RED }
                public record Item(String name, List<Item> parts) {}
                public record Page<T>(T value) {}
                public record Rejecting(int kind) {
                    public Rejecting {
                        switch (kind) {
                            case 0 -> throw new IllegalArgumentException("secret");
                            case 1 -> throw new java.time.DateTimeException("secret");
                            case 2 -> Json.parse("secret");
                        }
                    }
                }
                """;
        Map<String, JsonCodec<Object>> codecs = new HashMap<>();
        for (String mistake : MISTAKES) {
            String[] parts = mistake.split("\\|");
            String type = parts[0].strip();
            String text = parts[1].strip();
            if (!codecs.containsKey(type)) codecs.put(type, codec(type, declarations));
            JsonCodec<Object> codec = codecs.get(type);

            assertMistake(parts[2].strip(), () -> codec.read(text));
            assertMistake(parts[2].strip(), () -> codec.read(text.getBytes(StandardCharsets.UTF_8)));
        }
    }

    @Test
    void otherExceptionOfAConstructorPassesThrough() throws Exception {
        JsonCodec<Object> codec = codec("R", "public record R(int x) { public R { if (x > 0) throw new IllegalStateException(\"x\"); } }");

        assertEquals("x", assertThrows(IllegalStateException.class, () -> codec.read("{\"x\":1}")).getMessage());
    }

    @Test
    void invalidUtf8IsAMistakeAtItsPlace() throws Exception {
        JsonCodec<Object> codec = codec("List<String>", "");
        byte[] text = "[\"\u00E9\",\"a?\"]".getBytes(StandardCharsets.UTF_8);
        text[8] = (byte) 0xC3;

        assertMistake("line 1, column 8, [1]: not valid UTF-8", () -> codec.read(text));
        for (String before : List.of("", "[", "[\"a\"", "[\"a\",", "[\"a\"]")) {
            byte[] wrong = joined(before.getBytes(StandardCharsets.UTF_8), new byte[] {(byte) 0xFF, 0});
            String place = "line 1, column " + (before.length() + 1);
            String message = assertThrows(JsonException.class, () -> codec.read(wrong)).getMessage();
            assertTrue(message.startsWith(place) && message.endsWith(": not valid UTF-8"), message);
        }
        assertMistake("line 1, column 2, [0]: expected a value or ]", () -> codec.read("[\u00E9".getBytes(StandardCharsets.UTF_8)));
        assertMistake("line 1, column 3, [0]: half of a surrogate pair", () -> codec.read("[\"" + "\uD83D" + "\"]"));
        assertEquals(List.of("\uD83D\uDE00"), codec.read("[\"\\ud83d" + "\uDE00" + "\"]"));
    }

    @Test
    void numbersHaveTheSameValueInAnyForm() throws Exception {
        JsonCodec<Object> codec = codec("N", "public record N(int i, long l, double d, BigDecimal b) {}");

        for (String number : List.of("0", "-0", "7", "-7", "1.0", "1e2", "10E-1", "2147483647", "-2147483648", "100000000000000000e-10",
                "0.00", "1000000000.000000000"))
            assertReadLikeJson(codec, number, number, number, number);
        for (String malformed : List.of("000", "01.5", "-01", "1.", "1.x", ".5", "1ee1", "1e", "+1", "-"))
            for (int member = 0; member < 4; member++) {
                List<String> numbers = new ArrayList<>(Collections.nCopies(4, "0"));
                numbers.set(member, malformed);
                assertReadLikeJson(codec, numbers.get(0), numbers.get(1), numbers.get(2), numbers.get(3));
            }
        for (String number : List.of("0.1", "123456789.123456789", "9007199254740993", "9007199254740992.5", "0.000000000000000001",
                "123456789012345678", "1234567890123456789", "1.7976931348623157e308", "4.9e-324", "1e-400", "-0.0", "3.4028236e38",
                "8.5e-1", "0.1234567890123456789012345678901234567890"))
            assertReadLikeJson(codec, "0", "0", number, number);
        String largest = "9".repeat(900);
        assertReadLikeJson(codec, "0", "9223372036854775807", "0", largest);
        assertReadLikeJson(codec, "0", "-9223372036854775808", "0", "-" + largest + "e-1000");
        for (String decimal : List.of(largest + "9", "1e-1001", "1e1001"))
            assertMistake("line 1, column 24, b: expected a number with at most 900 digits and a scale from -1000 to 1000",
                    () -> codec.read("{\"i\":0,\"l\":0,\"d\":0,\"b\":" + decimal + "}"));
        assertEquals("{\"i\":0,\"l\":0,\"d\":0.0,\"b\":1E+1000}", codec.write(codec.read("{\"i\":0,\"l\":0,\"d\":0,\"b\":1e1000}")));
    }

    /** Digits are read in groups of eight bytes, and short lists without an array. */
    @Test
    void numbersAndListsOfEachLengthAreReadAlike() throws Exception {
        JsonCodec<Object> longs = codec("List<Long>", "");
        for (int length = 1; length <= 18; length++) {
            long number = Long.parseLong("987654321098765432".substring(0, length));
            for (int size = 0; size <= 20; size++) {
                List<Long> values = Collections.nCopies(size, size % 2 == 0 ? number : -number);
                assertEquals(values, longs.read(values.toString()));
                assertEquals(values, longs.read(longs.write(values)));
            }
            for (String after : List.of("a", "/", ":", "\u00B9", "\uFF11")) {
                String text = "[" + number + after + "      ]";
                assertMistake("line 1, column " + (length + 2) + ": expected a comma or ]", () -> longs.read(text));
            }
        }
    }

    @Test
    void mistakeInAListHasTheIndexOfItsElement() throws Exception {
        JsonCodec<Object> codec = codec("List<Integer>", "");
        for (int index = 0; index < 12; index++) {
            String before = "[" + "1,".repeat(index);
            int column = before.length() + 1;
            assertMistake("line 1, column " + column + ", [" + index + "]: expected a number", () -> codec.read(before + "true]"));
            if (index > 0) assertMistake("line 1, column " + column + ", [" + index + "]: expected a value", () -> codec.read(before + "]"));
            assertMistake("line 1, column " + (column + 1) + ": expected a comma or ]", () -> codec.read(before + "1;]"));
        }
    }

    @Test
    void ignoredNamesWithEqualHashCodesNeedNoQuadraticTime() throws Exception {
        JsonCodec<Object> codec = codec("Empty", "public record Empty() {}");
        List<String> names = List.of("");
        for (int length = 0; length < 16; length++)
            names = names.stream().flatMap(name -> Stream.of(name + "Aa", name + "BB")).toList();
        assertEquals(1, names.stream().mapToInt(String::hashCode).distinct().count());
        String members = names.stream().map(name -> "\"" + name + "\":0").collect(Collectors.joining(","));

        assertTimeoutPreemptively(Duration.ofSeconds(3), () -> codec.read("{" + members + "}"));
        String repeated = "{" + members + ",\"" + names.getFirst() + "\":0}";
        assertMistake("line 1, column " + (members.length() + 3) + ": a name occurs twice in an object", () -> codec.read(repeated));
    }

    /** Compares the values, or the acceptance, with those of the conversions of Json. */
    private static void assertReadLikeJson(JsonCodec<Object> codec, String small, String large, String real, String decimal) {
        String text = "{\"i\":" + small + ",\"l\":" + large + ",\"d\":" + real + ",\"b\":" + decimal + "}";
        JsonObject parsed;
        try {
            parsed = (JsonObject) Json.parse(text);
        } catch (JsonException rejected) {
            assertThrows(JsonException.class, () -> codec.read(text), text);
            return;
        }
        assertEquals("N[i=" + number(parsed, "i").toInt().orElseThrow() + ", l=" + number(parsed, "l").toLong().orElseThrow()
                + ", d=" + number(parsed, "d").toDouble().orElseThrow() + ", b=" + number(parsed, "b").toBigDecimal().orElseThrow() + "]",
                codec.read(text).toString());
    }

    private static JsonNumber number(JsonObject object, String name) {
        return (JsonNumber) object.members().get(name);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
            "List<String>        | Arrays.asList(\"a\", null)              | [1]: null",
            "List<Integer>       | Collections.singletonList(null)          | [0]: null",
            "List<String>        | List.of(\"a\", \"\\ud83d\")              | [1]: half of a surrogate pair",
            "Map<String, String> | Collections.singletonMap(null, \"\")     | .*: null",
            "Map<String, String> | Collections.singletonMap(\"secret\", null) | .*: null",
            "Double              | Double.NaN                               | not a finite number",
            "List<R>             | List.of(new R(1.0, null, null))          | [0].b: null",
            "List<R>             | List.of(new R(1.0, List.of(), null))     | [0].c: null",
            "R                   | new R(1.0 / 0, List.of(), Optional.empty()) | a: not a finite number",
            "R                   | new R(1.0, List.of(new BigDecimal(\"1e1001\")), Optional.empty())"
                    + " | b[0]: not a number with at most 900 digits and a scale from -1000 to 1000",
            "R                   | new R(1.0, List.of(), Optional.of(new R(1.0, null, null))) | c.b: null",
            "JsonValue           | deep(501)                                | more than 500 nested objects and arrays",
            "List<JsonValue>     | List.of(deep(500))                       | [0]: more than 500 nested objects and arrays"})
    void valueWithoutAJsonFormIsReportedWithItsPlace(String type, String value, String message) throws Exception {
        Class<?> web = load(type, """
                public static final Object VALUE = %s;
                public record R(double a, List<BigDecimal> b, Optional<R> c) {}
                static JsonValue deep(int levels) {
                    JsonValue value = new JsonNull();
                    for (int level = 0; level < levels; level++) value = new JsonArray(List.of(value));
                    return value;
                }
                """.formatted(value));
        JsonCodec<Object> codec = codecOf(web);
        Object invalid = web.getField("VALUE").get(null);

        JsonWriteException failure = assertThrows(JsonWriteException.class, () -> codec.write(invalid));
        assertEquals(message, failure.getMessage());
        assertNull(failure.getCause());
    }

    @Test
    void nullIsRejectedAndResultsCannotBeChanged() throws Exception {
        JsonCodec<Object> codec = codec("Map<String, List<Integer>>", "");
        @SuppressWarnings("unchecked")
        Map<String, List<Integer>> value = (Map<String, List<Integer>>) codec.read("{\"a\":[1,2,3]}");

        assertThrows(NullPointerException.class, () -> codec.read((String) null));
        assertThrows(NullPointerException.class, () -> codec.read((byte[]) null));
        assertThrows(NullPointerException.class, () -> codec.write(null));
        assertThrows(UnsupportedOperationException.class, value::clear);
        assertThrows(UnsupportedOperationException.class, () -> value.get("a").clear());
    }

    /** The text of the inner value is not part of the outer one. */
    @Test
    void exceptionOfAnAccessorPassesThroughUnchanged() throws Exception {
        Class<?> web = load("List<R>", """
                public static final Object JSON = List.of(new R(new Inner(0)));
                public static final Object OTHER = List.of(new R(new Inner(1)));
                public record R(Inner inner) {}
                public record Inner(int x) {
                    public int x() {
                        if (x > 0) throw new IllegalStateException("other");
                        return Json.write(new JsonArray(List.of(new JsonString("\\ud83d")))).length();
                    }
                }
                """);
        JsonCodec<Object> codec = codecOf(web);
        Object json = web.getField("JSON").get(null);
        Object other = web.getField("OTHER").get(null);

        assertEquals("half of a surrogate pair", assertThrows(JsonWriteException.class, () -> codec.write(json)).getMessage());
        assertEquals("other", assertThrows(IllegalStateException.class, () -> codec.write(other)).getMessage());
    }

    /** Such a record has other code for reading, for its constructor and for writing. */
    @Test
    void mistakesInALargeRecordHaveTheirPlaces() throws Exception {
        String components = IntStream.range(0, 70).mapToObj(index -> "int c" + index + ", ").collect(Collectors.joining());
        Class<?> web = load("R", "public static final Object VALUE = new R(" + "0, ".repeat(70) + "null);\n"
                + "public record R(" + components + "String last) { public R { if (c69 == 1) throw new IllegalArgumentException(); } }");
        JsonCodec<Object> codec = codecOf(web);
        Object value = web.getField("VALUE").get(null);
        List<String> members = new ArrayList<>(IntStream.range(0, 70).mapToObj(index -> "\"c" + index + "\":0").toList());
        members.add("\"last\":\"\"");

        assertEquals("last: null", assertThrows(JsonWriteException.class, () -> codec.write(value)).getMessage());
        for (int index = 0; index < 70; index++) {
            List<String> wrong = new ArrayList<>(members);
            wrong.set(index, "\"c" + index + "\":{}");
            String text = object(wrong);
            assertMistake("line 1, column " + (text.indexOf("{}") + 1) + ", c" + index + ": expected a number", () -> codec.read(text));
        }
        members.set(69, "\"c69\":1");
        assertMistake("line 1, column 1: the values are not allowed", () -> codec.read(object(members)));
    }

    /** Other languages can use characters in names that Java does not allow, so that no source can call the accessor. */
    @Test
    void componentWithANameThatJavaDoesNotAllowIsAnError() throws Exception {
        Library library = new LibraryBuilder(directory, "flags").source("base/Flags.java", "package base; public record Flags("
                + "boolean activeQ, int aXb, java.util.Optional<String> aNameThatIsLongQ) {}").install(directory.resolve("libraries"));
        libraries = List.of(renamed(library.jar(), Map.of("activeQ", "active?", "aXb", "a,b", "LongQ", "Long?")));

        List<String> errors = compile("@Service public static class Flags { public Flags(JsonCodec<base.Flags> codec) {} }").errors();

        assertEquals(1, errors.size(), errors::toString);
        assertTrue(errors.getFirst().contains("base.Flags cannot be converted from and to JSON: Java does not allow the name of its"
                + " component active?"), errors::toString);
    }

    /** A copy of the JAR in which other names of the same length replace those in its classes. */
    private Path renamed(Path jar, Map<String, String> names) throws IOException {
        Path copy = directory.resolve("renamed.jar");
        try (ZipFile original = new ZipFile(jar.toFile()); ZipOutputStream content = new ZipOutputStream(Files.newOutputStream(copy))) {
            for (ZipEntry entry : Collections.list(original.entries())) {
                String bytes = new String(original.getInputStream(entry).readAllBytes(), StandardCharsets.ISO_8859_1);
                for (var name : names.entrySet()) bytes = bytes.replace(name.getKey(), name.getValue());
                content.putNextEntry(new ZipEntry(entry.getName()));
                content.write(bytes.getBytes(StandardCharsets.ISO_8859_1));
                content.closeEntry();
            }
        }
        return copy;
    }

    /** The generated classes cannot use the bound of the type variable, which the constructor declares. */
    @ParameterizedTest
    @ValueSource(ints = {31, 32})
    void boundOfATypeVariableCanBeHidden(int numbers) throws Exception {
        libraries = List.of(new LibraryBuilder(directory, "bounds")
                .source("base/Kind.java", "package base; interface Kind {}")
                .source("base/Color.java", "package base; public enum Color implements Kind { RED }")
                .source("base/Large.java", "package base; public record Large<T extends Kind>(T value"
                        + IntStream.range(0, numbers).mapToObj(index -> ", int c" + index).collect(Collectors.joining()) + ") {}")
                .install(directory.resolve("libraries")).jar());
        String text = "{\"value\":\"RED\"" + IntStream.range(0, numbers).mapToObj(index -> ",\"c" + index + "\":" + index)
                .collect(Collectors.joining()) + "}";
        JsonCodec<Object> codec = codec("base.Large<base.Color>", "");

        assertEquals(text, codec.write(codec.read(text)));
    }

    /** The virtual machine does not compile a method with more than 8000 bytes. */
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 31, 32, 33, 64, 65, 254})
    void recordCanHaveAnyNumberOfComponents(int count) throws Exception {
        List<String> types = List.of("int", "Integer", "Optional<Integer>", "Optional<List<Integer>>", "String");
        List<String> texts = List.of("1", "2", "3", "[4]", "\"5\"");
        IntFunction<String> name = index -> index % 7 == 0 ? "aLongNameOfAComponent" + index : "c" + index;
        String components = IntStream.range(0, count).mapToObj(index -> types.get(index % 5) + " " + name.apply(index))
                .collect(Collectors.joining(", "));
        List<String> members = IntStream.range(0, count)
                .mapToObj(index -> "\"" + name.apply(index) + "\":" + texts.get(index % 5)).toList();
        JsonCodec<Object> codec = codec("R", "public record R(" + components + ") {}");

        String text = object(members);
        Object value = codec.read(text);
        assertEquals(text, codec.write(value));
        assertEquals(value, codec.read(object(members.reversed())));
        assertEquals(IntStream.range(0, count).mapToObj(index -> name.apply(index) + "="
                        + List.of("1", "2", "Optional[3]", "Optional[[4]]", "5").get(index % 5)).collect(Collectors.joining(", ", "R[", "]")),
                value.toString());
        List<String> required = IntStream.range(0, count).filter(index -> index % 5 != 2 && index % 5 != 3)
                .mapToObj(members::get).toList();
        assertEquals(object(required), codec.write(codec.read(object(required))));
        for (String member : required) {
            String missing = object(members.stream().filter(present -> !present.equals(member)).toList());
            assertMistake("line 1, column " + missing.length() + ": the member " + member.substring(1, member.indexOf('"', 1))
                    + " is missing", () -> codec.read(missing));
        }
        for (Path file : generatedClasses())
            ClassFile.of().parse(file).methods().stream().flatMap(method -> method.findAttribute(Attributes.code()).stream())
                    .forEach(code -> assertTrue(code.codeLength() <= 8000, file + " " + code.codeLength()));
    }

    @ParameterizedTest
    @CsvSource({"long, 32", "long, 100", "int, 253"})
    void deeplyNestedRecordFitsOnTheStackOfAVirtualThread(String type, int count) throws Exception {
        String members = IntStream.range(0, count).mapToObj(index -> "\"c" + index + "\":" + index).collect(Collectors.joining(","));
        JsonCodec<Object> codec = codec("R", "public record R(" + IntStream.range(0, count).mapToObj(index -> type + " c" + index + ", ")
                .collect(Collectors.joining()) + "Optional<R> inner) {}");
        String text = ("{" + members + ",\"inner\":").repeat(499) + "{" + members + "}" + "}".repeat(499);

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            assertEquals(text, executor.submit(() -> codec.write(codec.read(text))).get());
            String tooDeep = "{" + members + ",\"inner\":" + text + "}";
            String message = executor.submit(() -> assertThrows(JsonException.class, () -> codec.read(tooDeep)).getMessage()).get();
            assertTrue(message.endsWith(".inner: more than 500 nested objects and arrays"), message);
        }
    }

    private static List<String> suite() throws IOException {
        try (Stream<Path> files = Files.list(SUITE)) {
            return files.map(file -> file.getFileName().toString()).filter(name -> name.endsWith(".json")).sorted().toList();
        }
    }

    /** What Json rejects must not be accepted, also where the value is ignored. */
    @Test
    void acceptsTheSameTextsAsJson() throws Exception {
        JsonCodec<Object> value = codec("JsonValue", "");
        JsonCodec<Object> empty = codec("Empty", "public record Empty() {}");
        for (String name : suite()) {
            byte[] text = Files.readAllBytes(SUITE.resolve(name));
            byte[] member = Stream.of("{\"a\":".getBytes(StandardCharsets.UTF_8), text, "}".getBytes(StandardCharsets.UTF_8))
                    .reduce(new byte[0], JsonCodecTest::joined);

            assertEquals(outcome(() -> Json.parse(text)), outcome(() -> (JsonValue) value.read(text)), name);
            assertEquals(outcome(() -> Json.parse(member)).isEmpty(), outcome(() -> {
                empty.read(member);
                return Json.parse("0");
            }).isEmpty(), name);
        }
    }

    private static byte[] joined(byte[] first, byte[] second) {
        byte[] result = Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, result, first.length, second.length);
        return result;
    }

    private static Optional<JsonValue> outcome(Supplier<JsonValue> reading) {
        try {
            return Optional.of(reading.get());
        } catch (JsonException rejected) {
            return Optional.empty();
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "java.nio.file.Path      | java.nio.file.Path cannot be converted from and to JSON: " + POSSIBLE,
            "Object                  | java.lang.Object cannot be converted from and to JSON: " + POSSIBLE,
            "byte[]                  | byte[] cannot be converted from and to JSON: " + POSSIBLE,
            "Set<String>             | java.util.Set<java.lang.String> cannot be converted from and to JSON: " + POSSIBLE,
            "Map<Integer, String>    | java.util.Map<java.lang.Integer, java.lang.String> cannot be converted from and to JSON: " + POSSIBLE,
            "List                    | java.util.List cannot be converted from and to JSON: " + POSSIBLE,
            "Web                     | web.Web cannot be converted from and to JSON: " + POSSIBLE,
            "List<? extends String>  | java.util.List<? extends java.lang.String> cannot be converted from and to JSON: a type argument must not be a wildcard",
            "Optional<String>        | java.util.Optional<java.lang.String> cannot be converted from and to JSON: an Optional with a type argument can only be the type of a component",
            "List<Optional<String>>  | java.util.Optional<java.lang.String> cannot be converted from and to JSON: an Optional with a type argument can only be the type of a component",
            "Page<Optional<Optional<String>>> | java.util.Optional<java.lang.String>, the type of the component value of web.Web$Page, cannot be converted from and to JSON: an Optional with a type argument can only be the type of a component",
            "JsonObject              | jolt.json.JsonObject cannot be converted from and to JSON: use jolt.json.JsonValue",
            "Page                    | web.Web$Page cannot be converted from and to JSON: a generic record needs type arguments",
            "Hidden                  | web.Web$Hidden cannot be converted from and to JSON: it must be accessible from the generated classes in the package web",
            "Id<Hidden>              | web.Web$Id<web.Web$Hidden> cannot be converted from and to JSON: its type arguments must be accessible from the generated classes in the package web",
            "Bad                     | float, the type of the component x of web.Web$Bad, cannot be converted from and to JSON: " + POSSIBLE,
            "Page<List<Bad>>         | float, the type of the component x of web.Web$Bad, cannot be converted from and to JSON: " + POSSIBLE,
            "Node                    | web.Web$Left, the type of the component left of web.Web$Right, cannot be converted from and to JSON: a value would need another one without an end, unless it is in an Optional, a List or a Map",
            "Two<String>             | web.Web$Two<java.lang.String> cannot be converted from and to JSON: a module can convert at most 10000 different records",
            "Hiding<String>          | the type of the component next of web.Web$Hiding cannot be converted from and to JSON: type arguments can have at most 20 levels and 1000 parts",
            "Arrays<String>          | the type of the component next of web.Web$Arrays cannot be converted from and to JSON: type arguments can have at most 20 levels and 1000 parts",
            "Growing<String>         | the type of the component next of web.Web$Growing cannot be converted from and to JSON: type arguments can have at most 20 levels and 1000 parts",
            "Doubling<String>        | the type of the component next of web.Web$Doubling cannot be converted from and to JSON: type arguments can have at most 20 levels and 1000 parts"})
    void typeWithoutAJsonFormIsAnError(String type, String reason) throws Exception {
        // The second service shows that a type is not remembered after an error.
        List<String> errors = compile("""
                @Service public static class First { public First(
                JsonCodec<%1$s> first) {} }
                @Service public static class Second { public Second(
                JsonCodec<%1$s> second) {} }
                public record Page<T>(T value) {}
                public record Pair<A, B>(A a, B b) {}
                public record Bad(float x) {}
                public record Node(int x, Left left) {}
                public record Left(Right right) {}
                public record Right(Left left) {}
                private record Hidden(int x) {}
                public record Id<T>(long value) {}
                public record Growing<T>(Optional<Growing<List<T>>> next) {}
                public record Two<T>(Optional<Two<List<T>>> a, Optional<Two<Map<String, T>>> b) {}
                public record Hiding<T>(Optional<Hiding<List<? extends T>>> next) {}
                public record Arrays<T>(Optional<Arrays<T[]>> next) {}
                public record Doubling<T>(Optional<Doubling<Pair<T, T>>> next) {}
                """.formatted(type)).errors();

        assertEquals(2, errors.size(), errors::toString);
        for (String error : errors) assertTrue(error.contains(": error: " + reason + "\n"), errors::toString);
        assertTrue(errors.getFirst().contains("Web.java:10:"), errors::toString);
        assertTrue(errors.getLast().contains("Web.java:12:"), errors::toString);
    }

    @Test
    void typeArgumentsHaveAtMost20Levels() throws Exception {
        assertEquals("[".repeat(20) + "]".repeat(20),
                codec("List<".repeat(20) + "String" + ">".repeat(20), "").read("[".repeat(20) + "]".repeat(20)).toString());

        String type = "List<".repeat(21) + "String" + ">".repeat(21);
        List<String> errors = compile("@Service public static class First { public First(JsonCodec<" + type + "> x) {} }").errors();
        assertEquals(1, errors.size(), errors::toString);
        assertTrue(errors.getFirst().contains("error: the type cannot be converted from and to JSON:"
                + " type arguments can have at most 20 levels and 1000 parts"), errors::toString);
    }

    @ParameterizedTest
    @ValueSource(strings = {"JsonCodec x", "JsonCodec<?> x", "JsonCodec<? extends String> x", "JsonCodec<T> x", "JsonCodec<List<T>> x"})
    void codecNeedsACompleteType(String parameter) throws Exception {
        List<String> errors = compile("@Service public static class First<T> { public First(" + parameter + ") {} }").errors();

        assertEquals(1, errors.size(), errors::toString);
        assertTrue(errors.getFirst().contains("a JsonCodec needs a type argument without wildcards and type variables"), errors::toString);
    }

    /** The error for a cycle must be at the parameter that causes it. */
    @Test
    void codecIsNoDependency() throws Exception {
        String services = """
                @Service public static class First { public First(JsonCodec<String> codec,
                Second second) {} }
                @Service public static class Second { public Second(JsonCodec<String> codec%s) {} }
                """;
        ModuleCompiler.CompilationResult valid = compile(services.formatted(""));
        assertEquals(List.of("[web.Web$Second]", "[]"), valid.model().orElseThrow().objects().stream()
                .sorted(Comparator.comparing(object -> object.name()))
                .map(object -> object.dependencies().stream().map(dependency -> dependency.type()).toList().toString()).toList());

        List<String> errors = compile(services.formatted(",\nFirst first")).errors();
        assertEquals(1, errors.size(), errors::toString);
        assertTrue(Pattern.compile("Web\\.java:(10|12): error: ").matcher(errors.getFirst()).find(), errors::toString);
    }

    @Test
    void equalTypesShareOneClass() throws Exception {
        compile("""
                public record Point(int x) {}
                @Service public static class First { public First(JsonCodec<List<Point>> a, JsonCodec<List<Point>> b) {} }
                @Service public static class Second { public Second(JsonCodec<List<Point>> a, JsonCodec<Point> b) {} }
                """);

        assertEquals(2, generatedClasses().size());
    }

    private List<Path> generatedClasses() throws IOException {
        try (Stream<Path> files = Files.walk(output)) {
            return files.filter(file -> file.getFileName().toString().contains("$JoltJson")).toList();
        }
    }

    private static String object(List<String> members) { return "{" + String.join(",", members) + "}"; }

    /** A cause could contain a value. */
    private static void assertMistake(String message, Executable reading) {
        JsonException mistake = assertThrows(JsonException.class, reading);
        assertEquals(message, mistake.getMessage());
        assertNull(mistake.getCause());
    }

    private JsonCodec<Object> codec(String type, String declarations) throws Exception {
        return codecOf(load(type, declarations));
    }

    @SuppressWarnings("unchecked")
    private static JsonCodec<Object> codecOf(Class<?> web) throws ReflectiveOperationException {
        return (JsonCodec<Object>) web.getField("codec").get(null);
    }

    /** Creates the service that receives the codec as a release does. */
    private Class<?> load(String type, String declarations) throws Exception {
        ModuleCompiler.CompilationResult result = compile("""
                public static JsonCodec<?> codec;
                public Web(JsonCodec<%s> codec) { Web.codec = codec; }
                """.formatted(type) + declarations);
        assertEquals(List.of(), result.errors());
        List<URL> classPath = new ArrayList<>(List.of(output.toUri().toURL()));
        for (Path library : libraries) classPath.add(library.toUri().toURL());
        // The classes are loaded once and stay in use after this method.
        @SuppressWarnings("resource")
        ClassLoader loader = new URLClassLoader(classPath.toArray(URL[]::new), JsonCodecTest.class.getClassLoader());
        try {
            loader.loadClass(ModuleModel.bootstrapIn("web")).getMethod(ModuleModel.factoryOf(0)).invoke(null);
        } catch (InvocationTargetException e) {
            throw new AssertionError("the service was not created", e.getCause());
        }
        return loader.loadClass("web.Web");
    }

    /** The declarations start at line 9. */
    private ModuleCompiler.CompilationResult compile(String declarations) throws Exception {
        Path framework = Path.of(ModuleCompiler.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        boolean isService = declarations.contains("public Web(");
        String source = "package web;\nimport java.math.*;\nimport java.net.URI;\nimport java.time.*;\nimport java.util.*;\n"
                + "import jolt.api.*;\nimport jolt.json.*;\n" + (isService ? "@Service " : "") + "public class Web {\n" + declarations + "\n}";
        SourceModule module = ModuleFiles.module("web", List.of(new SourceFile(directory.resolve("web/Web.java"), source)), Set.of());
        output = Files.createTempDirectory(directory, "output");
        return ModuleCompiler.forRelease(framework, libraries).compile(module, output, List.of());
    }
}
