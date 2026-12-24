package jolt.processor;

import javax.lang.model.element.TypeElement;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** One object of the compile-time application model that analysis and generation share. */
record BeanModel(TypeElement origin, String typeName, List<String> interfaces, List<DependencyModel> dependencies) {
    BeanModel {
        interfaces = List.copyOf(interfaces);
        dependencies = List.copyOf(dependencies);
    }

    String fingerprint() {
        return part(typeName)
                + parts(interfaces.stream())
                + parts(dependencies.stream().map(DependencyModel::fingerprint));
    }

    static String part(String value) { return value.length() + ":" + value; }

    static String parts(Stream<String> values) {
        return part(values.map(BeanModel::part).collect(Collectors.joining()));
    }
}

/** What one constructor parameter asks for. */
sealed interface DependencyModel {
    String fingerprint();

    record OnClass(String type) implements DependencyModel {
        @Override
        public String fingerprint() { return "class " + type; }
    }

    record OnInterface(ReferenceModel reference) implements DependencyModel {
        @Override
        public String fingerprint() { return "interface " + reference.type(); }
    }

    record OnDirect(String type) implements DependencyModel {
        @Override
        public String fingerprint() { return "direct " + type; }
    }

    record OnAll(ReferenceModel reference) implements DependencyModel {
        @Override
        public String fingerprint() { return "all " + reference.type(); }
    }
}

/** An interface with its type arguments, and the methods that a reference to its implementation forwards. */
record ReferenceModel(String type, List<ForwardingMethod> methods) {
    ReferenceModel { methods = List.copyOf(methods); }
}

record ForwardingMethod(String name, List<TypeParameter> typeParameters, String returnType,
                        List<String> parameterTypes, List<String> exceptions) {
    ForwardingMethod {
        typeParameters = List.copyOf(typeParameters);
        parameterTypes = List.copyOf(parameterTypes);
        exceptions = List.copyOf(exceptions);
    }
}

record TypeParameter(String name, List<String> bounds) {
    TypeParameter { bounds = List.copyOf(bounds); }
}

/** The routes of one controller, which is also an object of the model. */
record ControllerModel(TypeElement origin, String typeName, List<RouteModel> routes) {
    ControllerModel { routes = List.copyOf(routes); }

    /** The codecs of the routes without repetition, in the order of their first use. */
    List<String> codecs() {
        return routes.stream().flatMap(route -> Stream.of(route.consumesCodec(), route.producesCodec()))
                .filter(Objects::nonNull).distinct().toList();
    }

    String fingerprint() {
        return BeanModel.part(typeName) + BeanModel.parts(routes.stream().map(RouteModel::fingerprint));
    }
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
