package greeting;

import jolt.api.Ids;
import jolt.api.Service;
import state.VisitorStore;

@Service
public final class GreetingService {
    private final String id = Ids.shortId(this);
    private final VisitorStore visitors;

    public GreetingService(VisitorStore visitors) { this.visitors = visitors; }

    public String greetJson(String visitor, String webId) {
        String name = normalized(visitor);
        return payload(name, "🚀 " + name.toUpperCase() + " JUST HIT THE LIVE API", "rocket +10", mode(), webId,
                visitors.visit(name, 10));
    }

    public String statsJson(String visitor, String webId) {
        String name = normalized(visitor);
        return payload(name, "Current live state", "rocket +10", mode(), webId, visitors.snapshot(name));
    }

    public String mode() { return "v3-api"; }

    public boolean bootstrapAllowed() { return false; }

    /** Structural marker ensures this edit exercises Tier 2 activation. */
    public String failureMarker() { return "bootstrap-failure"; }

    private static String normalized(String visitor) { return visitor.isBlank() ? "world" : visitor.strip(); }

    private String payload(String visitor, String message, String rule, String version,
                           String webId, VisitorStore.Snapshot state) {
        return "{" + "\"message\":" + json(message) + "," + "\"rule\":" + json(rule) + "," +
                "\"version\":" + json(version) + "," + "\"visitor\":" + json(visitor) + "," +
                "\"requests\":" + state.requests() + "," + "\"visits\":" + state.visits() + "," +
                "\"score\":" + state.score() + "," + "\"visitors\":" + state.visitors() + "," +
                "\"uptime_ms\":" + state.uptimeMs() + "," +
                "\"instances\":{\"web\":" + json(webId) + ",\"greeting\":" + json(id) +
                ",\"state\":" + json(visitors.instanceId()) + "}}";
    }

    private static String json(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }
}
