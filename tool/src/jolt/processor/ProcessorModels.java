package jolt.processor;

import javax.lang.model.element.TypeElement;
import java.util.List;

/** Immutable compile-time application model shared by analysis and generation. */
record BeanModel(TypeElement origin, String typeName, List<String> dependencies, List<RouteModel> routes) {
    BeanModel {
        dependencies = List.copyOf(dependencies);
        routes = List.copyOf(routes);
    }

    String fingerprint() {
        return typeName + "(" + String.join(",", dependencies) + ")" + routes;
    }
}

record RouteModel(String path, String method, boolean takesRequest) {}
