package service;

import jolt.api.Component;
import jolt.api.Ids;
import jolt.api.Registry;
import core.*;

public class Main implements Component {
    private final String id = Ids.shortId(this);
    private core.Main core;

    @Override
    public void init(Registry r) { core = (core.Main) r.get("core"); }

    public String greetJson(String visitor, String appId) {
        String name = visitor.isBlank() ? "world" : visitor.strip();
        core.Main.Snapshot state = core.visit(name, 10);
        return payload(name, "🚀 " + name.toUpperCase() + " JUST HIT THE LIVE API", "rocket +10", mode(), appId, state);
    }

    public String statsJson(String visitor, String appId) {
        String name = visitor.isBlank() ? "world" : visitor.strip();
        return payload(name, "Current live state", "rocket +10", mode(), appId, core.snapshot(name));
    }

    /** New public API forces service + app to rebuild while core survives. */
    public String mode() { return "v3-api"; }

    public String svcId() { return id; }

    private String payload(String visitor, String message, String rule, String version,
                           String appId, core.Main.Snapshot state) {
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
                "\"instances\":{\"app\":" + json(appId) + ",\"service\":" + json(id) +
                ",\"core\":" + json(core.coreId()) + "}}";
    }

    private static String json(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n") + "\"";
    }
}
