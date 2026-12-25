package com.example.visitors.greeting;

import static jolt.test.Checks.assertEquals;

import java.util.List;
import jolt.test.CasesFrom;
import jolt.test.JsonCases;
import jolt.test.Test;

class VisitsTest {
    record Visits(String visitor, int times) {}

    private final GreetingService greetings;

    VisitsTest(GreetingService greetings) { this.greetings = greetings; }

    static List<Visits> regulars() { return List.of(new Visits("Bob", 1), new Visits("Eve", 3)); }

    @Test("Visits of regulars are counted")
    @CasesFrom("regulars")
    void regularsAreCounted(Visits visits) { check(visits); }

    @Test("Visits from the file are counted")
    @JsonCases("visits.json")
    void listedAreCounted(Visits visits) { check(visits); }

    private void check(Visits visits) {
        for (int visit = 0; visit < visits.times(); visit++) greetings.greet(visits.visitor(), "web");
        assertEquals(visits.times(), greetings.stats(visits.visitor(), "web").visits());
    }
}
