package jolt.reload;

import java.util.Locale;

/** Mutable timing accumulator scoped to one reload transaction. */
final class ReloadProfile {
    private final long started = System.nanoTime();
    private String outcome = "reload";
    private long scanNanos;
    private long compileNanos;
    private long fingerprintNanos;
    private long applyNanos;

    void outcome(String value) { outcome = value; }
    void scannedSince(long phaseStart) { scanNanos += elapsed(phaseStart); }
    void compiledSince(long phaseStart) { compileNanos += elapsed(phaseStart); }
    void fingerprintedSince(long phaseStart) { fingerprintNanos += elapsed(phaseStart); }
    void appliedSince(long phaseStart) { applyNanos += elapsed(phaseStart); }
    String summary() {
        return String.format(Locale.ROOT,
                "profile: %s scan=%.2fms compile=%.2fms fingerprint=%.2fms apply=%.2fms total=%.2fms",
                outcome, millis(scanNanos), millis(compileNanos), millis(fingerprintNanos), millis(applyNanos),
                millis(elapsed(started)));
    }

    private static long elapsed(long started) { return System.nanoTime() - started; }
    private static double millis(long nanos) { return nanos / 1_000_000.0; }
}
