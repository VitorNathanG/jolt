package jolt.reload;

import jolt.runtime.ModuleLayers;
import jolt.source.ApplicationGraph;

import java.util.List;
import java.util.Optional;

/**
 * Complete application state published as one atomic reload unit.
 *
 * @param view what a component built from the objects of the layers, which is missing before the start
 */
record ActiveState<V>(ApplicationGraph graph, ModuleLayers layers, Optional<V> view) {
    ActiveState {
        if (!layers.sealed()) throw new IllegalArgumentException("active module layers must be sealed");
    }

    String graphDescription() { return graph.description(); }
    List<String> moduleOrder() { return graph.order(); }
}
