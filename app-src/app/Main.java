package app;

import jolt.api.Component;
import jolt.api.Ids;
import jolt.api.Registry;
import service.*;
import core.*;

/** Top layer: composes the layers below; ticked by the framework. */
public class Main implements Component {
    private final String id = Ids.shortId(this);
    private service.Main svc;
    private core.Main core;

    @Override
    public void init(Registry r) {
        svc = (service.Main) r.get("service");
        core = (core.Main) r.get("core");
    }

    @Override
    public String tick(Registry r) {
        return svc.greet("world") + "  [app@" + id + " svc@" + svc.svcId() + " core@" + core.coreId() + "]";
    }
}
