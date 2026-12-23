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
        StringBuilder value = new StringBuilder(part(typeName));
        dependencies.forEach(dependency -> value.append(part(dependency)));
        routes.forEach(route -> value.append(part(route.fingerprint())));
        return value.toString();
    }

    static String part(String value) { return value.length() + ":" + value; }
}

record RouteModel(String httpMethod, String path, String method, List<ParameterModel> parameters,
                  String consumesCodec, String producesCodec, String responseBodyType) {
    RouteModel { parameters = List.copyOf(parameters); }

    String fingerprint() {
        StringBuilder value = new StringBuilder();
        value.append(BeanModel.part(httpMethod)).append(BeanModel.part(path)).append(BeanModel.part(method));
        parameters.forEach(parameter -> value.append(BeanModel.part(parameter.fingerprint())));
        value.append(BeanModel.part(consumesCodec == null ? "" : consumesCodec));
        value.append(BeanModel.part(producesCodec == null ? "" : producesCodec));
        value.append(BeanModel.part(responseBodyType == null ? "" : responseBodyType));
        return value.toString();
    }
}

record ParameterModel(ParameterKind kind, String type) {
    String fingerprint() { return BeanModel.part(kind.name()) + BeanModel.part(type); }
}

enum ParameterKind { REQUEST, RAW_BYTES, RAW_STRING, TYPED_BODY }
