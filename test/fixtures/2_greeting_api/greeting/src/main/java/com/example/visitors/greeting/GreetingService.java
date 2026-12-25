package com.example.visitors.greeting;

import com.example.visitors.state.VisitorStore;
import jolt.api.Ids;
import jolt.api.Service;

@Service
public final class GreetingService {
    private final String id = Ids.shortId(this);
    private final VisitorStore visitors;

    public GreetingService(VisitorStore visitors) { this.visitors = visitors; }

    public Greeting greet(String visitor, String webId) {
        String name = normalized(visitor);
        return answer(name, "🚀 " + name.toUpperCase() + " JUST HIT THE LIVE API", webId, visitors.visit(name, 10));
    }

    public Greeting stats(String visitor, String webId) {
        String name = normalized(visitor);
        return answer(name, "Current live state", webId, visitors.snapshot(name));
    }

    /** New public API forces greeting + web to rebuild while state survives. */
    public String mode() { return "v3-api"; }

    public boolean bootstrapAllowed() { return true; }

    private static String normalized(String visitor) { return visitor.isBlank() ? "world" : visitor.strip(); }

    private Greeting answer(String visitor, String message, String webId, VisitorStore.Snapshot state) {
        return Greeting.of(message, "rocket +10", mode(), visitor, state,
                new Greeting.Instances(webId, id, visitors.instanceId()));
    }
}
