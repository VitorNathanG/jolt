package jolt.json;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.regex.Pattern;

/**
 * A number as it is written, so that nothing is rounded before the type is known. Therefore {@code 1} and {@code 1.0} are not
 * equal. A conversion is empty if the type cannot have the value.
 */
public record JsonNumber(String text) implements JsonValue {
    /** The time that BigDecimal needs to read a number grows with the square of its digits. */
    static final int MAX_LENGTH = 1000;
    static final String TOO_LONG = "a number has more than " + MAX_LENGTH + " characters";
    private static final Pattern GRAMMAR = Pattern.compile("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?");
    /** A zero with any exponent, also with one that BigDecimal rejects. */
    private static final Pattern ZERO = Pattern.compile("-?0(\\.0+)?([eE].*)?");

    /** Throws an IllegalArgumentException for a text that is no JSON number or has more than 1000 characters. */
    public JsonNumber {
        if (text.length() > MAX_LENGTH) throw new IllegalArgumentException(TOO_LONG);
        if (!GRAMMAR.matcher(text).matches()) throw new IllegalArgumentException("not a JSON number");
    }

    public static JsonNumber of(long value) { return new JsonNumber(Long.toString(value)); }

    /** Throws an IllegalArgumentException for NaN and infinity, which JSON does not have. */
    public static JsonNumber of(double value) { return new JsonNumber(Double.toString(value)); }

    /** Throws an IllegalArgumentException for a value whose text has more than 1000 characters. */
    public static JsonNumber of(BigDecimal value) { return new JsonNumber(value.toString()); }

    public OptionalInt toInt() {
        OptionalLong value = toLong();
        return value.isPresent() && value.getAsLong() == (int) value.getAsLong()
                ? OptionalInt.of((int) value.getAsLong()) : OptionalInt.empty();
    }

    /** The form does not matter: {@code 1.0} and {@code 1e2} are integers. */
    public OptionalLong toLong() {
        if (ZERO.matcher(text).matches()) return OptionalLong.of(0);
        Optional<BigDecimal> value = toBigDecimal();
        if (value.isEmpty()) return OptionalLong.empty();
        try {
            // Compares the number of digits with the exponent first, so that a huge one causes no calculation.
            return OptionalLong.of(value.get().longValueExact());
        } catch (ArithmeticException noLong) {
            return OptionalLong.empty();
        }
    }

    /** The nearest double, which is zero for a value that is too small. Empty if it is infinite. */
    public OptionalDouble toDouble() {
        double value = Double.parseDouble(text);
        return Double.isInfinite(value) ? OptionalDouble.empty() : OptionalDouble.of(value);
    }

    /**
     * The value with the digits and scale as written, and empty if its exponent is outside of the range of BigDecimal. The
     * exponent can still be huge. Check the scale of a number from outside before you calculate with it, because an
     * addition to {@code 1e1000000000} or its conversion to a BigInteger needs a billion digits.
     */
    public Optional<BigDecimal> toBigDecimal() {
        try {
            return Optional.of(new BigDecimal(text));
        } catch (NumberFormatException exponentOutOfRange) {
            return Optional.empty();
        }
    }
}
