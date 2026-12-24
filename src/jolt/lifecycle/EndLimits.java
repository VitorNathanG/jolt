package jolt.lifecycle;

import java.math.BigDecimal;
import java.time.Duration;

/** How long Jolt waits for running requests at the end of the process, and for objects that it closes. */
public record EndLimits(Duration requests, Duration closing) {
    public static final EndLimits DEFAULT = new EndLimits(Duration.ofSeconds(5), Duration.ofSeconds(4));

    /** The time to report what was not completed. */
    private static final Duration RESERVE = Duration.ofMillis(500);

    public EndLimits {
        if (!requests.isPositive() || !closing.isPositive())
            throw new IllegalArgumentException("a limit must be longer than zero");
    }

    /** Longer than the requests and the closing together, and than {@link #halt}. Only blocked output reaches it. */
    Duration end() {
        Duration both = requests.plus(closing);
        return (both.compareTo(halt()) > 0 ? both : halt()).plus(RESERVE);
    }

    /** Longer than a failed start takes to close its objects. */
    Duration halt() { return closing.plusSeconds(1); }

    /** A limit as messages show it. */
    public static String inSeconds(Duration limit) {
        return BigDecimal.valueOf(limit.toNanos(), 9).stripTrailingZeros().toPlainString() + " seconds";
    }
}
