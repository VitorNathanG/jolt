package jolt.test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class ChecksTest {
    static Stream<Arguments> equalValues() {
        return Stream.of(Arguments.of(1, 1L), Arguments.of((byte) 3, 3.0), Arguments.of(new BigDecimal("1.50"), 1.5),
                Arguments.of(Double.NaN, Float.NaN), Arguments.of(Double.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY), Arguments.of(null, null), Arguments.of("a", "a"),
                Arguments.of(new int[][] {{1}, {2}}, new int[][] {{1}, {2}}), Arguments.of(List.of(1), List.of(1)));
    }

    static Stream<Arguments> differentValues() {
        return Stream.of(Arguments.of(1, 2, "expected 1 but was 2"), Arguments.of(1, null, "expected 1 but was null"),
                Arguments.of("", " ", "expected  but was  "),
                Arguments.of(new Object() { @Override public String toString() { return null; } }, 1, "expected null but was 1"),
                Arguments.of(9_007_199_254_740_993L, 9_007_199_254_740_992.0,
                        "expected 9007199254740993 but was 9.007199254740992E15"),
                Arguments.of(1, "1", "expected 1 (java.lang.Integer) but was 1 (java.lang.String)"),
                Arguments.of(new int[] {1}, new int[] {2}, "expected [1] but was [2]"),
                Arguments.of(Double.POSITIVE_INFINITY, 1L, "expected Infinity but was 1"),
                Arguments.of(new BigDecimal("1e400"), Double.POSITIVE_INFINITY, "expected 1E+400 but was Infinity"),
                Arguments.of(Float.NEGATIVE_INFINITY, BigInteger.TEN.pow(400).negate(), "expected -Infinity but was -1" + "0".repeat(400)),
                Arguments.of(new AtomicInteger(1), 1,
                        "expected 1 (java.util.concurrent.atomic.AtomicInteger) but was 1 (java.lang.Integer)"));
    }

    @ParameterizedTest
    @MethodSource("equalValues")
    void numbersAreComparedByValueAndArraysByTheirElements(Object expected, Object actual) {
        assertDoesNotThrow(() -> Checks.assertEquals(expected, actual));
    }

    @ParameterizedTest
    @MethodSource("differentValues")
    void differenceShowsBothValues(Object expected, Object actual, String message) {
        AssertionError error = assertThrows(AssertionError.class, () -> Checks.assertEquals(expected, actual));
        assertEquals(message, error.getMessage());
    }

    @Test
    void expectedExceptionIsReturned() {
        IllegalStateException thrown = new IllegalStateException("closed");
        assertSame(thrown, Checks.assertThrows(RuntimeException.class, () -> { throw thrown; }));
        assertEquals("expected java.lang.RuntimeException but nothing was thrown", assertThrows(AssertionError.class,
                () -> Checks.assertThrows(RuntimeException.class, () -> {})).getMessage());
        AssertionError other = assertThrows(AssertionError.class,
                () -> Checks.assertThrows(ArithmeticException.class, () -> { throw thrown; }));
        assertEquals("expected java.lang.ArithmeticException but was java.lang.IllegalStateException", other.getMessage());
        assertSame(thrown, other.getCause());
    }

    @Test
    void falseConditionFails() {
        assertDoesNotThrow(() -> Checks.assertTrue(true));
        assertEquals("not ready", assertThrows(AssertionError.class, () -> Checks.assertTrue(false, "not ready")).getMessage());
    }
}
