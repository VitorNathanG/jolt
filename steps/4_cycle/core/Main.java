package core;

import jolt.api.Component;
import jolt.api.Ids;
import app.*;

public class Main implements Component {
    private final String id = Ids.shortId(this);
    private int ticks = 0;

    public int next() { return ++ticks; }

    public String flavor() { return "rebuilt-core"; }

    public String coreId() { return id; }
}
