package jolt.reload;

import jolt.api.HttpRequest;
import jolt.api.HttpResponse;
import jolt.runtime.ModuleLayers;
import jolt.source.ApplicationGraph;

import java.util.List;

/** Complete application state published as one atomic reload unit. */
record ActiveState(ApplicationGraph graph, ModuleLayers layers) {
    ActiveState {
        if (!layers.sealed()) throw new IllegalArgumentException("active module layers must be sealed");
    }

    HttpResponse<byte[]> dispatch(HttpRequest request) throws Throwable { return layers.dispatch(request); }
    String graphDescription() { return graph.description(); }
    List<String> moduleOrder() { return graph.order(); }
}
