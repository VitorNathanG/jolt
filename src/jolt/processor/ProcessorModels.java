package jolt.processor;

import jolt.model.Dependency;
import jolt.model.ObjectModel;
import jolt.model.Position;
import jolt.model.WiringText;

import javax.lang.model.element.TypeElement;
import java.lang.classfile.Signature;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BinaryOperator;
import java.util.stream.Stream;

/** One service or controller, with the name of its class in the source and at run time. */
record BeanModel(TypeElement origin, String typeName, String binaryName, List<String> interfaces,
                 List<DependencyModel> dependencies) {
    BeanModel {
        interfaces = List.copyOf(interfaces);
        dependencies = List.copyOf(dependencies);
    }

    ConstructedObject object() { return ConstructedObject.of(binaryName, binaryName, interfaces, dependencies); }
}

/** An object that generated code creates, with one dependency for each parameter of its constructor. */
record ConstructedObject(ObjectModel model, List<DependencyModel> dependencies) {
    ConstructedObject { dependencies = List.copyOf(dependencies); }

    static ConstructedObject of(String type, String origin, List<String> interfaces, List<DependencyModel> dependencies) {
        return new ConstructedObject(new ObjectModel(type, origin, interfaces,
                dependencies.stream().map(DependencyModel::dependency).toList()), dependencies);
    }

    ClassDesc type() { return ClassDesc.of(model.type()); }
}

/** What one constructor parameter asks for, with what the generated code for it needs. */
sealed interface DependencyModel {
    Dependency dependency();

    /** The erased type of the parameter. */
    ClassDesc parameterType();

    record OnClass(ClassDesc parameterType, Dependency dependency) implements DependencyModel {}

    record OnInterface(ReferenceModel reference, Dependency dependency) implements DependencyModel {
        @Override public ClassDesc parameterType() { return reference.type(); }
    }

    record OnDirect(ClassDesc parameterType, Dependency dependency) implements DependencyModel {}

    record OnAll(ReferenceModel reference, Dependency dependency) implements DependencyModel {
        @Override public ClassDesc parameterType() { return ConstantDescs.CD_List; }
    }
}

/**
 * An interface, and the methods that a reference to its implementation forwards. The text with the type arguments selects
 * the implementation, and the signature is that of the type in class files.
 */
record ReferenceModel(String text, ClassDesc type, Signature.ClassTypeSig signature, List<ForwardedMethod> methods) {
    ReferenceModel { methods = List.copyOf(methods); }
}

record ForwardedMethod(String name, MethodTypeDesc descriptor) {}

/** The routes of one controller, and the place of its declaration. */
record ControllerModel(BeanModel bean, Position position, List<RouteModel> routes) {
    private static final BinaryOperator<CodecModel> FIRST_IN_SOURCE = BinaryOperator.minBy(
            Comparator.comparing(codec -> codec.dependency().position(),
                    Comparator.comparingInt(Position::line).thenComparingInt(Position::offset)));

    ControllerModel { routes = List.copyOf(routes); }

    /** The codecs of the routes without repetition, in the order of their first use. */
    Collection<CodecModel> codecs() {
        Map<ClassDesc, CodecModel> codecs = new LinkedHashMap<>();
        routes.stream().flatMap(route -> Stream.of(route.consumesCodec(), route.producesCodec()))
                .filter(Objects::nonNull)
                .forEach(codec -> codecs.merge(codec.type(), codec, FIRST_IN_SOURCE));
        return codecs.values();
    }

    String fingerprint() {
        return WiringText.part(bean.binaryName()) + WiringText.parts(routes.stream().map(RouteModel::fingerprint));
    }
}

/** A codec, and the dependency at the annotation that names it. */
record CodecModel(ClassDesc type, Dependency dependency) {}

/** The codecs and the response body type are null if the route needs none. */
record RouteModel(String httpMethod, String path, String method, boolean isStatic, List<ParameterModel> parameters,
                  CodecModel consumesCodec, CodecModel producesCodec, BodyType responseBodyType) {
    RouteModel { parameters = List.copyOf(parameters); }

    String fingerprint() {
        StringBuilder value = new StringBuilder();
        value.append(WiringText.part(httpMethod)).append(WiringText.part(path)).append(WiringText.part(method));
        parameters.forEach(parameter -> value.append(WiringText.part(parameter.fingerprint())));
        value.append(WiringText.part(consumesCodec == null ? "" : consumesCodec.type().descriptorString()));
        value.append(WiringText.part(producesCodec == null ? "" : producesCodec.type().descriptorString()));
        value.append(WiringText.part(responseBodyType == null ? "" : responseBodyType.text()));
        return value.toString();
    }
}

record ParameterModel(ParameterKind kind, BodyType type) {
    String fingerprint() { return WiringText.part(kind.name()) + WiringText.part(type.text()); }
}

enum ParameterKind { REQUEST, RAW_BYTES, RAW_STRING, TYPED_BODY }

/** The type of a value, with its signature in class files if a class cannot represent it completely. */
record BodyType(ClassDesc erasure, Optional<Signature.RefTypeSig> signature) {
    String text() { return signature.map(Signature::signatureString).orElseGet(erasure::descriptorString); }
}
