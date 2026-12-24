package jolt.reload;

import jolt.config.SettingSources;
import jolt.runtime.ModuleLayers;
import jolt.source.ApplicationGraph;

import java.util.List;
import java.util.Optional;

/**
 * Complete application state published as one atomic reload unit.
 *
 * @param settings the sources from which the configuration records of the layers were created
 * @param view what a component built from the objects of the layers, which is missing before the start
 * @param version the requests that use the objects of the layers
 */
record ActiveState<V>(ApplicationGraph graph, ModuleLayers layers, SettingSources settings, Optional<V> view,
                      ApplicationVersions.Version version) {
    ActiveState {
        if (!layers.sealed()) throw new IllegalArgumentException("active module layers must be sealed");
    }

    String graphDescription() { return graph.description(); }
    List<String> moduleOrder() { return graph.order(); }
}
