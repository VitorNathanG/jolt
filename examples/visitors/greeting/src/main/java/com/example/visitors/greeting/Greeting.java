package com.example.visitors.greeting;

import com.example.visitors.state.VisitorStore;

/** The answer to a visitor. The dashboard reads its members as JSON. */
public record Greeting(String message, String rule, String version, String visitor, long requests, int visits, int score,
                       int visitors, long uptime_ms, Instances instances) {
    /** Short names of the objects that answered, which show whether a reload kept them. */
    public record Instances(String web, String greeting, String state) {}

    static Greeting of(String message, String rule, String version, String visitor, VisitorStore.Snapshot state,
                       Instances instances) {
        return new Greeting(message, rule, version, visitor, state.requests(), state.visits(), state.score(),
                state.visitors(), state.uptimeMs(), instances);
    }
}
