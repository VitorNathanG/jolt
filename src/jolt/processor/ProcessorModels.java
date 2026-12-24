package jolt.processor;

import jolt.model.Dependency;
import jolt.model.ObjectModel;
import jolt.model.Position;
import jolt.model.WiringText;

import javax.lang.model.element.TypeElement;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BinaryOperator;
import java.util.stream.Stream;

/** One service or controller, with the name of its class in generated code and at run time. */
record BeanModel(TypeElement origin, String typeName, String binaryName, List<String> interfaces,
                 List<DependencyModel> dependencies) {
    BeanModel {
        interfaces = List.copyOf(interfaces);
        dependencies = List.copyOf(dependencies);
    }

    ObjectModel object() {
        return new ObjectModel(binaryName, binaryName, interfaces,
                dependencies.stream().map(DependencyModel::dependency).toList());
    }
}

/** What one constructor parameter asks for, with what the generated code for it needs. */
sealed interface DependencyModel {
    Dependency dependency();

    /** The type name is that in generated code. */
    record OnClass(String typeName, Dependency dependency) implements DependencyModel {}

    record OnInterface(ReferenceModel reference, Dependency dependency) implements DependencyModel {}

    record OnDirect(Dependency dependency) implements DependencyModel {}

    record OnAll(ReferenceModel reference, Dependency dependency) implements DependencyModel {}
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

/** The routes of one controller, and the place of its declaration. */
record ControllerModel(BeanModel bean, Position position, List<RouteModel> routes) {
    private static final BinaryOperator<CodecModel> FIRST_IN_SOURCE = BinaryOperator.minBy(
            Comparator.comparing(codec -> codec.dependency().position(),
                    Comparator.comparingInt(Position::line).thenComparingInt(Position::offset)));

    ControllerModel { routes = List.copyOf(routes); }

    /** The codecs of the routes without repetition, in the order of their first use. */
    Collection<CodecModel> codecs() {
        Map<String, CodecModel> codecs = new LinkedHashMap<>();
        routes.stream().flatMap(route -> Stream.of(route.consumesCodec(), route.producesCodec()))
                .filter(Objects::nonNull)
                .forEach(codec -> codecs.merge(codec.typeName(), codec, FIRST_IN_SOURCE));
        return codecs.values();
    }

    String fingerprint() {
        return WiringText.part(bean.typeName()) + WiringText.parts(routes.stream().map(RouteModel::fingerprint));
    }
}

/** A codec by its name in generated code, and the dependency at the annotation that names it. */
record CodecModel(String typeName, Dependency dependency) {}

/** The codecs and the response body type are null if the route needs none. */
record RouteModel(String httpMethod, String path, String method, List<ParameterModel> parameters,
                  CodecModel consumesCodec, CodecModel producesCodec, String responseBodyType) {
    RouteModel { parameters = List.copyOf(parameters); }

    String fingerprint() {
        StringBuilder value = new StringBuilder();
        value.append(WiringText.part(httpMethod)).append(WiringText.part(path)).append(WiringText.part(method));
        parameters.forEach(parameter -> value.append(WiringText.part(parameter.fingerprint())));
        value.append(WiringText.part(consumesCodec == null ? "" : consumesCodec.typeName()));
        value.append(WiringText.part(producesCodec == null ? "" : producesCodec.typeName()));
        value.append(WiringText.part(responseBodyType == null ? "" : responseBodyType));
        return value.toString();
    }
}

record ParameterModel(ParameterKind kind, String type) {
    String fingerprint() { return WiringText.part(kind.name()) + WiringText.part(type); }
}

enum ParameterKind { REQUEST, RAW_BYTES, RAW_STRING, TYPED_BODY }
