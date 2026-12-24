package jolt.source;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class SourceNamesTest {
    @Test
    void onlyFatalErrorsOfTheJvmAreThrownAgain() {
        OutOfMemoryError fatal = new OutOfMemoryError();

        assertSame(fatal, assertThrows(OutOfMemoryError.class,
                () -> SourceNames.requireNotFatal(new IllegalStateException(new RuntimeException(fatal)))));
        assertDoesNotThrow(() -> SourceNames.requireNotFatal(new IllegalStateException(new StackOverflowError())));
        assertDoesNotThrow(() -> SourceNames.requireNotFatal(new RuntimeException(new AssertionError())));
    }
}
