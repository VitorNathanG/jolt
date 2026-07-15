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

    public String greet(String who) {
        return "Greetings, " + shout(who) + " (greeter v3, new API) tick#" + core.next();
    }

    /** New public method: the module's API surface changed. */
    public String shout(String who) { return who.toUpperCase() + "!"; }

    public String svcId() { return id; }
}
