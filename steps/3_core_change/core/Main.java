package core;

import jolt.api.Component;
import jolt.api.Ids;

import java.util.HashMap;
import java.util.Map;

public class Main implements Component {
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

    /** New core API forces every dependent layer to rebuild and resets state. */
    public String generation() { return "core-v2"; }

    public String coreId() { return id; }
}
