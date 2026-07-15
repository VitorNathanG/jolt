package core;

import jolt.api.Component;
import jolt.api.Ids;

/** Bottom layer: owns the "expensive" state (the tick counter). */
public class Main implements Component {
    private final String id = Ids.shortId(this);
    private int ticks = 0;

    public int next() { return ++ticks; }

    public String coreId() { return id; }
}
