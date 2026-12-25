package com.example.visitors.greeting;

import static jolt.test.Checks.assertEquals;

import jolt.test.After;
import jolt.test.Before;
import jolt.test.Case;
import jolt.test.Test;

class GreetingServiceTest {
    private final GreetingService greetings;
    private Greeting first;

    GreetingServiceTest(GreetingService greetings) { this.greetings = greetings; }

    @Before
    void greetAda() { first = greetings.greet("Ada", "web"); }

    @After
    void forget() { first = null; }

    @Test
    void greetingHasTheName() { assertEquals("Hello, Ada!", first.message()); }

    @Test
    @Case({"Bob", "1"})
    @Case({"  Eve ", "3"})
    void visitsAreCounted(String visitor, int times) {
        for (int visit = 0; visit < times; visit++) greetings.greet(visitor, "web");
        assertEquals(times, greetings.stats(visitor, "web").visits());
    }
}
