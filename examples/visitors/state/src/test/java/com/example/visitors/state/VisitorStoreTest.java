package com.example.visitors.state;

import static jolt.test.Checks.assertEquals;

import java.util.List;
import java.util.stream.Stream;
import jolt.test.Before;
import jolt.test.Limit;
import jolt.test.NamedTest;
import jolt.test.Nested;
import jolt.test.Test;
import jolt.test.Tests;

/** Creates its object itself, so each test has an empty store. */
class VisitorStoreTest {
    private final VisitorStore store = new VisitorStore();

    @Test
    void unknownVisitorHasNoVisits() { assertEquals(0, store.snapshot("Ada").visits()); }

    @Test
    @Limit(seconds = 5)
    void manyVisitsAreCounted() {
        for (int visit = 0; visit < 10_000; visit++) store.visit("Ada", 1);
        assertEquals(10_000, store.snapshot("Ada").visits());
    }

    @Tests
    List<NamedTest> visitorsAreSeparate() {
        return Stream.of("Ada", "Bob").map(name -> new NamedTest(name, () -> {
            store.visit(name, 1);
            assertEquals(1, store.snapshot(name).visits());
        })).toList();
    }

    @Nested
    class AfterAVisit {
        @Before
        void visit() { store.visit("Ada", 7); }

        @Test
        void scoreIsKnown() { assertEquals(7, store.snapshot("Ada").score()); }

        @Test
        void otherVisitorsAreStillUnknown() { assertEquals(0, store.snapshot("Bob").visits()); }
    }
}
