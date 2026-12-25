package com.example.visitors.state;

import jolt.api.Ids;
import jolt.api.Service;

import java.util.HashMap;
import java.util.Map;

@Service
public final class VisitorStore {
    public record Snapshot(long requests, int visits, int score, int visitors, long uptimeMs) {}
    private final String id = Ids.shortId(this);
    private final long startedAt = System.nanoTime();
    private final Map<String, Integer> visits = new HashMap<>();
    private final Map<String, Integer> scores = new HashMap<>();
    private long requests;

    public synchronized Snapshot visit(String visitor, int points) {
        requests++;
        visits.merge(visitor, 1, Integer::sum);
        scores.merge(visitor, points, Integer::sum);
        return snapshot(visitor);
    }

    public synchronized Snapshot snapshot(String visitor) {
        return new Snapshot(requests, visits.getOrDefault(visitor, 0), scores.getOrDefault(visitor, 0),
                visits.size(), (System.nanoTime() - startedAt) / 1_000_000);
    }

    /** New state API forces the full dependent graph to rebuild. */
    public String generation() { return "state-v2"; }
    public String instanceId() { return id; }
}
