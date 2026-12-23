package greeting;

import jolt.api.Ids;
import jolt.api.Service;
import state.VisitorStore;

/** Business rules expressed as an ordinary constructor-injected service. */
@Service
public final class GreetingService {
    private final String id = Ids.shortId(this);
    private final VisitorStore visitors;

    public GreetingService(VisitorStore visitors) { this.visitors = visitors; }

    public String greetJson(String visitor, String webId) {
        String name = normalized(visitor);
        return payload(name, "Hello, " + name + "!", "classic +1", "v1", webId,
                visitors.visit(name, 1));
    }

    public String statsJson(String visitor, String webId) {
        String name = normalized(visitor);
        return payload(name, "Current live state", "classic +1", "v1", webId,
                visitors.snapshot(name));
    }

    public boolean bootstrapAllowed() { return true; }

    private static String normalized(String visitor) {
        return visitor.isBlank() ? "world" : visitor.strip();
    }

    private String payload(String visitor, String message, String rule, String version,
                           String webId, VisitorStore.Snapshot state) {
        return "{" +
                "\"message\":" + json(message) + "," +
                "\"rule\":" + json(rule) + "," +
                "\"version\":" + json(version) + "," +
                "\"visitor\":" + json(visitor) + "," +
                "\"requests\":" + state.requests() + "," +
                "\"visits\":" + state.visits() + "," +
                "\"score\":" + state.score() + "," +
                "\"visitors\":" + state.visitors() + "," +
                "\"uptime_ms\":" + state.uptimeMs() + "," +
                "\"instances\":{\"web\":" + json(webId) + ",\"greeting\":" + json(id) +
                ",\"state\":" + json(visitors.instanceId()) + "}}";
    }

    private static String json(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n") + "\"";
    }
}
