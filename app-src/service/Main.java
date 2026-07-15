package service;

import jolt.api.Component;
import jolt.api.Ids;
import jolt.api.Registry;
import core.*;

/** Middle layer: business logic over core's state. */
public class Main implements Component {
    private final String id = Ids.shortId(this);
    private core.Main core;

    @Override
    public void init(Registry r) { core = (core.Main) r.get("core"); }

    public String greet(String who) {
        return "Hello, " + who + "! (greeter v1) tick#" + core.next();
    }

    public String svcId() { return id; }
}
