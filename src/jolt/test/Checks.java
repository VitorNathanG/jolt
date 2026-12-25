package jolt.test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.Objects;

/** Checks of tests, which fail with an {@link AssertionError}. */
public final class Checks {
    private Checks() {}

    /** Compares numbers of different classes by value, and arrays by their elements. */
    public static void assertEquals(Object expected, Object actual) {
        if (areEqual(expected, actual)) return;
        String expectedText = textOf(expected);
        String actualText = textOf(actual);
        boolean needsClasses = expectedText.equals(actualText) && expected != null && actual != null;
        throw new AssertionError("expected " + expectedText + (needsClasses ? " (" + expected.getClass().getName() + ")" : "")
                + " but was " + actualText + (needsClasses ? " (" + actual.getClass().getName() + ")" : ""));
    }

    public static void assertTrue(boolean condition) { assertTrue(condition, "expected true but was false"); }

    public static void assertTrue(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    /** Returns the exception of the call, which must have the type. */
    public static <T extends Throwable> T assertThrows(Class<T> type, TestCall call) {
        try {
            call.run();
        } catch (Throwable thrown) {
            if (type.isInstance(thrown)) return type.cast(thrown);
            throw new AssertionError("expected " + type.getName() + " but was " + thrown.getClass().getName(), thrown);
        }
        throw new AssertionError("expected " + type.getName() + " but nothing was thrown");
    }

    private static boolean areEqual(Object expected, Object actual) {
        if (expected instanceof Number first && actual instanceof Number second && first.getClass() != second.getClass())
            return haveSameValue(first, second);
        return Objects.deepEquals(expected, actual);
    }

    /** Numbers of other classes than those of the JDK for values, such as counters, are never equal to one of another class. */
    private static boolean haveSameValue(Number first, Number second) {
        if (!isValue(first) || !isValue(second)) return false;
        if (isFinite(first) != isFinite(second)) return false;
        if (!isFinite(first)) return Double.compare(first.doubleValue(), second.doubleValue()) == 0;
        return exact(first).compareTo(exact(second)) == 0;
    }

    private static boolean isValue(Number number) {
        return switch (number) {
            case Byte _, Short _, Integer _, Long _, Float _, Double _, BigInteger _, BigDecimal _ -> true;
            default -> false;
        };
    }

    private static boolean isFinite(Number number) {
        return switch (number) {
            case Float value -> Float.isFinite(value);
            case Double value -> Double.isFinite(value);
            default -> true;
        };
    }

    private static BigDecimal exact(Number number) {
        return switch (number) {
            case BigDecimal value -> value;
            case BigInteger value -> new BigDecimal(value);
            case Float value -> new BigDecimal(value);
            case Double value -> new BigDecimal(value);
            default -> BigDecimal.valueOf(number.longValue());
        };
    }

    private static String textOf(Object value) {
        // A value can describe itself with null.
        if (value == null || !value.getClass().isArray()) return String.valueOf((Object) String.valueOf(value));
        String list = Arrays.deepToString(new Object[] {value});
        return list.substring(1, list.length() - 1);
    }
}
