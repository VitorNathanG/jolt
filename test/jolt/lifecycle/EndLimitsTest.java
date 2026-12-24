package jolt.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class EndLimitsTest {
    @Test
    void defaultsAreFiveAndFourSeconds() {
        assertEquals(new EndLimits(Duration.ofSeconds(5), Duration.ofSeconds(4)), EndLimits.DEFAULT);
    }

    /** With short limits for requests, the wait for the halt after a failed start decides. */
    @ParameterizedTest
    @CsvSource({"PT5S, PT4S, PT9.5S, PT5S", "PT0.3S, PT0.4S, PT1.9S, PT1.4S"})
    void endIsLongerThanItsParts(Duration requests, Duration closing, Duration end, Duration halt) {
        EndLimits limits = new EndLimits(requests, closing);

        assertEquals(end, limits.end());
        assertEquals(halt, limits.halt());
    }

    @ParameterizedTest
    @CsvSource({"PT5S, 5 seconds", "PT0.3S, 0.3 seconds", "PT90S, 90 seconds"})
    void messagesShowPlainNumbers(Duration limit, String text) { assertEquals(text, EndLimits.inSeconds(limit)); }
}
