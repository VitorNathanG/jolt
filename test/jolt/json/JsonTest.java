package jolt.json;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class JsonTest {
    private static final JsonValue ZERO = new JsonNumber("0");
    private static final String FACE = "\uD83D\uDE00";
    private static final String HIGH = FACE.substring(0, 1);
    private static final String LOW = FACE.substring(1);

    /** A text, its value, and the text that is written for the value. */
    static List<Arguments> texts() {
        return List.of(
                Arguments.of(" \t\r\nnull \t\r\n", new JsonNull(), "null"),
                Arguments.of("true", new JsonBoolean(true), "true"),
                Arguments.of("false", new JsonBoolean(false), "false"),
                Arguments.of("-0", new JsonNumber("-0"), "-0"),
                Arguments.of("10.250E+07", new JsonNumber("10.250E+07"), "10.250E+07"),
                Arguments.of("0.0e-1", new JsonNumber("0.0e-1"), "0.0e-1"),
                Arguments.of("1".repeat(1000), new JsonNumber("1".repeat(1000)), "1".repeat(1000)),
                Arguments.of("\"\"", new JsonString(""), "\"\""),
                Arguments.of("\"\\\"\\\\\\/\\b\\f\\n\\r\\t\\u001F\\u0041\"", new JsonString("\"\\/\b\f\n\r\t\u001FA"),
                        "\"\\\"\\\\/\\b\\f\\n\\r\\t\\u001fA\""),
                Arguments.of("\"/ \u007F\u00E9\u2028" + FACE + "\"", new JsonString("/ \u007F\u00E9\u2028" + FACE),
                        "\"/ \u007F\u00E9\u2028" + FACE + "\""),
                Arguments.of("\"\\n\\t" + FACE + "a\\\"b\\ud83D\\uDe00\\\\\"", new JsonString("\n\t" + FACE + "a\"b" + FACE + "\\"),
                        "\"\\n\\t" + FACE + "a\\\"b" + FACE + "\\\\\""),
                Arguments.of("\"\\u00e9\\u2028\"", new JsonString("\u00E9\u2028"), "\"\u00E9\u2028\""),
                Arguments.of("\"" + "a".repeat(1000) + "\"", new JsonString("a".repeat(1000)), "\"" + "a".repeat(1000) + "\""),
                Arguments.of("[\"" + "\\u001F\\ud83d\\ude00".repeat(300) + "\",\"\\n\"]",
                        array(new JsonString(("\u001F" + FACE).repeat(300)), new JsonString("\n")),
                        "[\"" + ("\\u001f" + FACE).repeat(300) + "\",\"\\n\"]"),
                Arguments.of("[ ]", array(), "[]"),
                Arguments.of("{ }", new JsonObject(Map.of()), "{}"),
                Arguments.of("[ [ ] , { } , 0 ]", array(array(), new JsonObject(Map.of()), ZERO), "[[],{},0]"),
                Arguments.of("{ \"\" : [ 0 ] , \"\\u0061\\n\" : { \"\" : null } }",
                        object("", array(ZERO), "a\n", object("", new JsonNull())), "{\"\":[0],\"a\\n\":{\"\":null}}"));
    }

    @ParameterizedTest
    @MethodSource("texts")
    void textIsReadAndWritten(String text, JsonValue value, String written) {
        assertEquals(value, Json.parse(text));
        assertEquals(value, Json.parse(text.getBytes(StandardCharsets.UTF_8)));
        assertEquals(written, Json.write(value));
        assertArrayEquals(written.getBytes(StandardCharsets.UTF_8), Json.writeUtf8(value));
        assertEquals(value, Json.parse(written));
    }

    /** Such texts have no form in UTF-8. */
    @Test
    void oneHalfOfAPairCanBeAnEscape() {
        assertEquals(new JsonString(FACE), Json.parse("\"\\ud83d" + LOW + "\""));
        assertEquals(new JsonString(FACE), Json.parse("\"" + HIGH + "\\ude00\""));
    }

    /** Strings are read and written in blocks, so a character must have the same meaning at every place of a block. */
    @Test
    void characterHasTheSameMeaningAtEveryPlace() {
        Map<String, String> written = Map.of("\"", "\\\"", "\\", "\\\\", "\n", "\\n", "\u001F", "\\u001f", "?", "?", "\u007F", "\u007F",
                "\u00E9", "\u00E9", "\u2028", "\u2028", "\uFFFD", "\uFFFD", FACE, FACE);
        for (int before = 0; before < 27; before++)
            for (int after = 0; after < 27; after++)
                for (Map.Entry<String, String> character : written.entrySet()) {
                    JsonString value = new JsonString("a".repeat(before) + character.getKey() + "b".repeat(after));
                    String text = "\"" + "a".repeat(before) + character.getValue() + "b".repeat(after) + "\"";

                    assertEquals(text, Json.write(value));
                    assertEquals(value, Json.parse(text));
                    assertEquals(value, Json.parse(text.getBytes(StandardCharsets.UTF_8)));
                }
    }

    @Test
    void halfOfAPairIsNotWrittenAtAnyPlace() {
        for (int before = 0; before < 27; before++) {
            JsonString value = new JsonString("a".repeat(before) + LOW + "b".repeat(9));
            assertFails(IllegalArgumentException.class, "half of a surrogate pair", () -> Json.write(value));
        }
    }

    /** The rest of a string is read in another way after an escape. */
    @ParameterizedTest
    @ValueSource(strings = {"", "\\n"})
    void mistakeInAStringIsFoundAtEveryPlace(String escape) {
        for (int before = 0; before < 27; before++) {
            String start = "\"" + escape + "a".repeat(before);
            String place = "line 1, column " + (start.length() + 1) + ": ";
            assertFails(JsonException.class, place + "a control character must be an escape", () -> Json.parse(start + "\n" + "b".repeat(9) + "\""));
            assertFails(JsonException.class, place + "wrong escape", () -> Json.parse(start + "\\x" + "b".repeat(9) + "\""));
            assertFails(JsonException.class, place + "half of a surrogate pair", () -> Json.parse(start + HIGH + "b".repeat(9) + "\""));
            byte[] invalid = (start + "?" + "b".repeat(9) + "\"").getBytes(StandardCharsets.UTF_8);
            invalid[start.length()] = (byte) 0xC3;
            assertFails(JsonException.class, "byte " + start.length() + " is not valid UTF-8", () -> Json.parse(invalid));
        }
    }

    @Test
    void membersKeepTheirOrderButAreEqualInAnyOrder() {
        String text = "{\"j\":0,\"c\":0,\"i\":0,\"a\":0,\"h\":0,\"b\":0,\"g\":0,\"d\":0,\"f\":0,\"e\":0}";

        assertEquals(text, Json.write(Json.parse(text)));
        assertEquals(Json.parse("{\"b\":1,\"a\":0}"), Json.parse("{\"a\":0,\"b\":1}"));
    }

    static List<Arguments> mistakes() {
        String first = "line 1, column 1: ";
        String half = "half of a surrogate pair";
        String escape = "wrong escape";
        return List.of(
                Arguments.of("", first + "expected a value"),
                Arguments.of(" ", "line 1, column 2: expected a value"),
                Arguments.of("\uFEFF1", first + "a byte order mark is not allowed"),
                Arguments.of("\u00A01", first + "expected a value"),
                Arguments.of("\f1", first + "expected a value"),
                Arguments.of("NaN", first + "expected a value"),
                Arguments.of("'a'", first + "expected a value"),
                Arguments.of("+1", first + "expected a value"),
                Arguments.of(".5", first + "expected a value"),
                Arguments.of("\uFF11", first + "expected a value"),
                Arguments.of("// a\n1", first + "expected a value"),
                Arguments.of("trUe", "line 1, column 3: expected true"),
                Arguments.of("falsE", "line 1, column 5: expected false"),
                Arguments.of("nul", "line 1, column 4: expected null"),
                Arguments.of("nulll", "line 1, column 5: expected the end of the text"),
                Arguments.of("1 2", "line 1, column 3: expected the end of the text"),
                Arguments.of("01", "line 1, column 2: expected the end of the text"),
                Arguments.of("1\0", "line 1, column 2: expected the end of the text"),
                Arguments.of("-", "line 1, column 2: expected a digit"),
                Arguments.of("1.", "line 1, column 3: expected a digit"),
                Arguments.of("1.e1", "line 1, column 3: expected a digit"),
                Arguments.of("1e+", "line 1, column 4: expected a digit"),
                Arguments.of("1\uFF11", "line 1, column 2: expected the end of the text"),
                Arguments.of("[" + "1".repeat(1001) + "]", "line 1, column 2: a number has more than 1000 characters"),
                Arguments.of("1".repeat(1000) + ".x", first + "a number has more than 1000 characters"),
                Arguments.of("1".repeat(999) + "e+1", first + "a number has more than 1000 characters"),
                Arguments.of("[", "line 1, column 2: expected a value or ]"),
                Arguments.of("[,", "line 1, column 2: expected a value or ]"),
                Arguments.of("[1,]", "line 1, column 4: expected a value"),
                Arguments.of("[1 2]", "line 1, column 4: expected a comma or ]"),
                Arguments.of("[1}", "line 1, column 3: expected a comma or ]"),
                Arguments.of("{", "line 1, column 2: expected a name or }"),
                Arguments.of("{a:1}", "line 1, column 2: expected a name or }"),
                Arguments.of("{\"a\" 1}", "line 1, column 6: expected a colon"),
                Arguments.of("{\"a\":}", "line 1, column 6: expected a value"),
                Arguments.of("{\"a\":1,}", "line 1, column 8: expected a name"),
                Arguments.of("{\"a\":1]", "line 1, column 7: expected a comma or }"),
                Arguments.of("{\"a\":1,\"\\u0061\" 2}", "line 1, column 8: a name occurs twice in an object"),
                Arguments.of("\"a", "line 1, column 3: expected a closing quote"),
                Arguments.of("\"a\\", "line 1, column 4: expected the rest of an escape"),
                Arguments.of("\"a\\u00g0\"", "line 1, column 3: " + escape),
                Arguments.of("\"\\u\uFF11000\"", "line 1, column 2: " + escape),
                Arguments.of("\"\\U0041\"", "line 1, column 2: " + escape),
                Arguments.of("\"a\\ude00\"", "line 1, column 3: " + half),
                Arguments.of("{\"\\ud83d\":1}", "line 1, column 3: " + half),
                Arguments.of("\"\\ud83d\\ud83d\\ude00\"", "line 1, column 2: " + half),
                Arguments.of("\"\\ud83da\"", "line 1, column 2: " + half),
                Arguments.of("\"\\ud83d\n\"", "line 1, column 2: " + half),
                Arguments.of("\"\\ud83d\\n\"", "line 1, column 2: " + half),
                Arguments.of("\"\\ud83d\\q\"", "line 1, column 2: " + half),
                Arguments.of("\"\\ud83d\\u0", "line 1, column 11: expected the rest of an escape"),
                Arguments.of("\"" + FACE + "\u00E9" + LOW + "\"", "line 1, column 5: " + half),
                Arguments.of("\"" + HIGH + "\\ude00\" x", "line 1, column 11: expected the end of the text"),
                Arguments.of("[\n1,\n  x]", "line 3, column 3: expected a value"),
                Arguments.of("[\r\n1,\r\n  x]", "line 3, column 3: expected a value"),
                Arguments.of("[{\"a\":".repeat(250) + "[0]" + "}]".repeat(250),
                        "line 1, column 1501: more than 500 nested objects and arrays"),
                Arguments.of("[".repeat(200_000), "line 1, column 501: more than 500 nested objects and arrays"));
    }

    @ParameterizedTest
    @MethodSource("mistakes")
    void firstMistakeIsReportedWithItsPlace(String text, String message) {
        assertFails(JsonException.class, message, () -> Json.parse(text));
    }

    @Test
    void invalidUtf8IsReportedBeforeOtherMistakes() {
        assertFails(JsonException.class, "byte 3 is not valid UTF-8", () -> Json.parse(bytes('x', '"', 'a', 0xC0, 0x80)));
        assertFails(JsonException.class, "byte 1 is not valid UTF-8", () -> Json.parse(bytes('"', 0xED, 0xA0, 0xBD, '"')));
        assertFails(JsonException.class, "byte 1 is not valid UTF-8", () -> Json.parse(bytes('"', 0xE0, 0x80, 0xAF, '"')));
        assertFails(JsonException.class, "byte 1 is not valid UTF-8", () -> Json.parse(bytes('"', 0xF0, 0x80, 0x80, 0xAF, '"')));
        assertFails(JsonException.class, "byte 3 is not valid UTF-8", () -> Json.parse(bytes('"', 0xC3, 0xA9, 0xF0, 0x9F, 0x98)));
        assertFails(JsonException.class, "line 1, column 1: a byte order mark is not allowed",
                () -> Json.parse(bytes(0xEF, 0xBB, 0xBF, '1')));
    }

    @Test
    void changedTextIsRejectedOrHasAValueThatCanBeWritten() {
        String text = "{\"a\":[-10.5e+2,0,1E-2,true,false,null],\"\\\"\\\\\\/\\b\\f\\n\\r\\t\\u00e9\\ud83d\\ude00\u00E9\u2028" + FACE
                + "\" : {\"b\": [ ]\r\n\t, \"c\":{ } }}";
        assertEquals(Json.parse(text), Json.parse(Json.write(Json.parse(text))));

        for (int end = 0; end < text.length(); end++) {
            String prefix = text.substring(0, end);
            String place = prefix.contains("\n") ? "line 2, column " + (end - prefix.indexOf('\n')) : "line 1, column " + (end + 1);
            String message = assertThrows(JsonException.class, () -> Json.parse(prefix), prefix).getMessage();
            assertTrue(message.startsWith(place + ": "), () -> prefix + " " + message);
        }
        for (int index = 0; index < text.length(); index++) {
            assertRejectedOrWritten(text.substring(0, index) + text.substring(index + 1));
            for (char replacement : "\"\\{}[],:0-e\u0001".toCharArray())
                assertRejectedOrWritten(text.substring(0, index) + replacement + text.substring(index + 1));
        }
    }

    @Test
    void largeBufferGrowsUpToTheLargestArray() {
        assertEquals(2000, JsonOutput.grownLength(1000, 1001));
        assertEquals(Integer.MAX_VALUE - 8, JsonOutput.grownLength(1 << 30, (1 << 30) + 1));
        assertThrows(OutOfMemoryError.class, () -> JsonOutput.grownLength(1 << 30, Integer.MAX_VALUE));
    }

    private static void assertRejectedOrWritten(String text) {
        JsonValue value;
        try {
            value = Json.parse(text);
        } catch (JsonException rejected) {
            return;
        }
        assertEquals(value, Json.parse(Json.write(value)), text);
    }

    @Test
    void deepestValueCanBeUsedInAVirtualThread() throws Exception {
        String text = "[{\"a\":".repeat(250) + "0" + "}]".repeat(250);

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            executor.submit(() -> {
                JsonValue value = Json.parse(text);
                assertEquals(text, Json.write(value));
                assertEquals(value, Json.parse(text));
                assertEquals(value.hashCode(), Json.parse(text).hashCode());
                assertEquals(value.toString(), Json.parse(text).toString());
                assertFails(IllegalArgumentException.class, "more than 500 nested objects and arrays",
                        () -> Json.write(new JsonArray(List.of(value))));
            }).get();
        }
    }

    @Test
    void onlyOpenObjectsAndArraysCountAsNested() {
        String text = "[" + "[],{},[0],{\"a\":0},".repeat(501) + "0]";

        assertEquals(text, Json.write(Json.parse(text)));
    }

    /** A text, and its value as each type, or null if the type cannot have it. */
    static List<Arguments> numbers() {
        return List.of(
                Arguments.of("2147483647", 2147483647, 2147483647L, 2147483647.0, BigDecimal.valueOf(2147483647L)),
                Arguments.of("-2147483648", -2147483648, -2147483648L, -2147483648.0, BigDecimal.valueOf(-2147483648L)),
                Arguments.of("2147483648", null, 2147483648L, 2147483648.0, BigDecimal.valueOf(2147483648L)),
                Arguments.of("-2147483649", null, -2147483649L, -2147483649.0, BigDecimal.valueOf(-2147483649L)),
                Arguments.of("9223372036854775807", null, Long.MAX_VALUE, 0x1p63, BigDecimal.valueOf(Long.MAX_VALUE)),
                Arguments.of("-9223372036854775808", null, Long.MIN_VALUE, -0x1p63, BigDecimal.valueOf(Long.MIN_VALUE)),
                Arguments.of("9223372036854775808", null, null, 0x1p63, new BigDecimal(BigInteger.TWO.pow(63))),
                Arguments.of("-9223372036854775809", null, null, -0x1p63,
                        new BigDecimal(BigInteger.TWO.pow(63).add(BigInteger.ONE).negate())),
                Arguments.of("1.0", 1, 1L, 1.0, BigDecimal.valueOf(10, 1)),
                Arguments.of("1e2", 100, 100L, 100.0, BigDecimal.valueOf(1, -2)),
                Arguments.of("10e-1", 1, 1L, 1.0, BigDecimal.valueOf(10, 1)),
                Arguments.of("1" + "0".repeat(900) + "e-900", 1, 1L, 1.0, new BigDecimal(BigInteger.TEN.pow(900), 900)),
                Arguments.of("0." + "0".repeat(900) + "1e901", 1, 1L, 1.0, BigDecimal.ONE),
                Arguments.of("1.5", null, null, 1.5, BigDecimal.valueOf(15, 1)),
                Arguments.of("-0", 0, 0L, -0.0, BigDecimal.ZERO),
                Arguments.of("0.00", 0, 0L, 0.0, BigDecimal.valueOf(0, 2)),
                Arguments.of("0e3", 0, 0L, 0.0, BigDecimal.valueOf(0, -3)),
                Arguments.of("0e1000000000", 0, 0L, 0.0, BigDecimal.valueOf(0, -1000000000)),
                Arguments.of("0e99999999999", 0, 0L, 0.0, null),
                Arguments.of("-0e99999999999", 0, 0L, -0.0, null),
                Arguments.of("1e-400", null, null, 0.0, BigDecimal.valueOf(1, 400)),
                Arguments.of("1e400", null, null, null, BigDecimal.valueOf(1, -400)),
                Arguments.of("1e1000000000", null, null, null, BigDecimal.valueOf(1, -1000000000)),
                Arguments.of("1e-1000000000", null, null, 0.0, BigDecimal.valueOf(1, 1000000000)),
                Arguments.of("1e2147483647", null, null, null, BigDecimal.valueOf(1, -2147483647)),
                Arguments.of("1e-2147483647", null, null, 0.0, BigDecimal.valueOf(1, 2147483647)),
                Arguments.of("1e99999999999", null, null, null, null),
                Arguments.of("1e-99999999999", null, null, 0.0, null));
    }

    @ParameterizedTest
    @MethodSource("numbers")
    void numberIsConvertedOnlyToTypesThatHaveIt(String text, Integer asInt, Long asLong, Double asDouble, BigDecimal asDecimal) {
        JsonNumber number = new JsonNumber(text);

        assertEquals(Optional.ofNullable(asInt), number.toInt().stream().boxed().findFirst());
        assertEquals(Optional.ofNullable(asLong), number.toLong().stream().boxed().findFirst());
        assertEquals(Optional.ofNullable(asDouble), number.toDouble().stream().boxed().findFirst());
        assertEquals(Optional.ofNullable(asDecimal), number.toBigDecimal());
    }

    @Test
    void numberIsCreatedFromAValue() {
        assertEquals("-9223372036854775808", JsonNumber.of(Long.MIN_VALUE).text());
        assertEquals("-0.0", JsonNumber.of(-0.0).text());
        assertEquals("1.0E-5", JsonNumber.of(0.00001).text());
        assertEquals("1.50", JsonNumber.of(new BigDecimal("1.50")).text());
        assertEquals("1E+3", JsonNumber.of(new BigDecimal("1e3")).text());
    }

    @Test
    void valueWithoutAJsonFormIsRejected() {
        for (String text : List.of("", "-", "01", ".5", "1.", "1e", "+1", "1,2", "1 ", "1\n", "\uFF11"))
            assertFails(IllegalArgumentException.class, "not a JSON number", () -> new JsonNumber(text));
        assertFails(IllegalArgumentException.class, "not a JSON number", () -> JsonNumber.of(Double.NaN));
        assertFails(IllegalArgumentException.class, "not a JSON number", () -> JsonNumber.of(Double.NEGATIVE_INFINITY));
        String tooLong = "a number has more than 1000 characters";
        assertFails(IllegalArgumentException.class, tooLong, () -> new JsonNumber("1".repeat(1001)));
        assertFails(IllegalArgumentException.class, tooLong, () -> JsonNumber.of(new BigDecimal("1".repeat(1001))));
        for (String text : List.of(HIGH, LOW, HIGH + "a", LOW + HIGH, HIGH + FACE)) {
            assertFails(IllegalArgumentException.class, "half of a surrogate pair", () -> Json.write(new JsonString(text)));
            assertFails(IllegalArgumentException.class, "half of a surrogate pair", () -> Json.write(object(text, ZERO)));
        }
    }

    @Test
    void nullIsRejected() {
        List<Executable> calls = List.of(
                () -> new JsonObject(null), () -> new JsonArray(null), () -> new JsonString(null), () -> new JsonNumber(null),
                () -> new JsonObject(Collections.singletonMap(null, ZERO)), () -> new JsonObject(Collections.singletonMap("a", null)),
                () -> new JsonArray(Collections.singletonList(null)), () -> Json.parse((String) null),
                () -> Json.parse((byte[]) null), () -> Json.write(null), () -> Json.writeUtf8(null));

        for (Executable call : calls) assertThrows(NullPointerException.class, call);
    }

    @Test
    void valuesCannotBeChanged() {
        Map<String, JsonValue> members = new LinkedHashMap<>(Map.of("a", ZERO));
        List<JsonValue> elements = new ArrayList<>(List.of(ZERO));
        JsonObject object = new JsonObject(members);
        JsonArray array = new JsonArray(elements);

        members.clear();
        elements.clear();

        assertEquals("{\"a\":0}", Json.write(object));
        assertEquals("[0]", Json.write(array));
        assertThrows(UnsupportedOperationException.class, () -> object.members().clear());
        assertThrows(UnsupportedOperationException.class, () -> array.elements().clear());
    }

    /** A cause could contain the text. */
    private static void assertFails(Class<? extends Exception> type, String message, Executable call) {
        Exception failure = assertThrows(type, call);
        assertEquals(message, failure.getMessage());
        assertNull(failure.getCause());
    }

    private static JsonArray array(JsonValue... elements) { return new JsonArray(List.of(elements)); }

    private static JsonObject object(String name, JsonValue value) { return new JsonObject(Map.of(name, value)); }

    private static JsonObject object(String first, JsonValue firstValue, String second, JsonValue secondValue) {
        Map<String, JsonValue> members = new LinkedHashMap<>();
        members.put(first, firstValue);
        members.put(second, secondValue);
        return new JsonObject(members);
    }

    private static byte[] bytes(int... values) {
        byte[] bytes = new byte[values.length];
        for (int index = 0; index < values.length; index++) bytes[index] = (byte) values[index];
        return bytes;
    }
}
