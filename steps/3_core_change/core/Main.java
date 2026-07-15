package core;

import jolt.api.Component;
import jolt.api.Ids;

public class Main implements Component {
    private final String id = Ids.shortId(this);
    private int ticks = 0;

    public int next() { return ++ticks; }

    /** New public method on the bottom layer: everything above must drop. */
    public String flavor() { return "rebuilt-core"; }

    public String coreId() { return id; }
}
