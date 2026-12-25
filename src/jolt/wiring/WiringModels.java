package jolt.wiring;

import jolt.config.SettingConverter;
import jolt.json.JsonCodec;
import jolt.model.Dependency;
import jolt.model.ObjectModel;
import jolt.model.Position;
import jolt.model.SettingModel;
import jolt.spi.Setting;
import jolt.web.HttpRequest;
import jolt.web.spi.RequestValue;
import jolt.web.spi.RoutePath;

import java.lang.classfile.Signature;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BinaryOperator;
import java.util.stream.Stream;

/** One service or controller. */
record BeanModel(CompiledClass origin, List<String> interfaces, List<ArgumentModel> arguments) {
    BeanModel {
        interfaces = List.copyOf(interfaces);
        arguments = List.copyOf(arguments);
    }

    List<DependencyModel> dependencies() { return ArgumentModel.dependenciesIn(arguments); }

    /** The parameter of the constructor for a dependency, by its index among all dependencies. */
    CompiledParameter parameterOf(int dependency) {
        return origin.constructor().parameters().get(arguments.indexOf(dependencies().get(dependency)));
    }

    /** The name of its class in the source. */
    String typeName() { return origin.qualifiedName(); }

    /** The name of its class at run time. */
    String binaryName() { return origin.binaryName(); }

    ConstructedObject object() { return ConstructedObject.of(binaryName(), binaryName(), interfaces, arguments); }
}

/** An object that generated code creates. */
sealed interface GeneratedObject {
    ObjectModel model();
}

/** A record that is created from the configuration. */
record ConfigurationModel(CompiledClass origin, String prefix, List<String> interfaces, List<ComponentModel> components)
        implements GeneratedObject {
    ConfigurationModel {
        interfaces = List.copyOf(interfaces);
        components = List.copyOf(components);
    }

    @Override
    public ObjectModel model() {
        return new ObjectModel(origin.binaryName(), origin.binaryName(), interfaces,
                new ObjectModel.Configuration(components.stream().map(ComponentModel::setting).toList()));
    }
}

/** A component with its type in the source. */
record ComponentModel(String name, ComponentType type, Signature declared, Optional<String> defaultText,
                      SettingModel setting) {}

/** The type of the values of a component or of a route parameter. An enum has the class with its constants. */
record ComponentType(Setting.Type type, Optional<CompiledClass> constants, Setting.Shape shape) {
    /** Why the text cannot be the default of a value with this type. */
    Optional<String> problemWithDefault(String name, String text) {
        return SettingConverter.problemWithDefault(new Setting(name, type, shape, Optional.empty()), text,
                constants.map(CompiledClass::enumConstants).orElse(List.of()));
    }
}

/** An object with one argument for each parameter of its constructor. */
record ConstructedObject(ObjectModel model, List<ArgumentModel> arguments) implements GeneratedObject {
    ConstructedObject { arguments = List.copyOf(arguments); }

    static ConstructedObject of(String type, String origin, List<String> interfaces, List<? extends ArgumentModel> arguments) {
        return new ConstructedObject(new ObjectModel(type, origin, interfaces, new ObjectModel.Component(
                ArgumentModel.dependenciesIn(arguments).stream().map(DependencyModel::dependency).toList())), List.copyOf(arguments));
    }

    List<DependencyModel> dependencies() { return ArgumentModel.dependenciesIn(arguments); }

    ClassDesc type() { return ClassDesc.of(model.name()); }
}

/** The result of a static method, with one dependency for each of its parameters. */
record ResourceModel(ObjectModel model, CompiledMethod method, List<DependencyModel> dependencies) implements GeneratedObject {
    ResourceModel { dependencies = List.copyOf(dependencies); }
}

/** What the generated code passes for one parameter. */
sealed interface ArgumentModel {
    /** The erased type of the parameter. */
    ClassDesc parameterType();

    /** A generated codec. It is no object of the application, so nothing depends on it. */
    record Codec(JsonType type) implements ArgumentModel {
        static final ClassDesc TYPE = ClassTypes.typeOf(JsonCodec.class);

        @Override public ClassDesc parameterType() { return TYPE; }
    }

    static List<DependencyModel> dependenciesIn(List<? extends ArgumentModel> arguments) {
        return arguments.stream().filter(DependencyModel.class::isInstance).map(DependencyModel.class::cast).toList();
    }
}

/** An object that one parameter asks for, with what the generated code for it needs. */
sealed interface DependencyModel extends ArgumentModel {
    Dependency dependency();

    record OnClass(ClassDesc parameterType, Dependency dependency) implements DependencyModel {}

    /** A resource with a generic class, which its text selects. */
    record OnResource(ClassDesc parameterType, Dependency dependency) implements DependencyModel {}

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
 * the implementation. The hidden names are those of member types, which a class inherits from the interface, and of type variables.
 */
record ReferenceModel(String text, ClassDesc type, Signature.ClassTypeSig signature, List<ForwardedMethod> methods,
                      Set<String> hiddenNames) {
    ReferenceModel {
        methods = List.copyOf(methods);
        hiddenNames = Set.copyOf(hiddenNames);
    }
}

/**
 * A method that a class must have to implement an interface without type arguments. It calls the declaration in the owner, to whose types
 * it casts some arguments, and perhaps the result to its own.
 */
record ForwardedMethod(String name, List<Signature.TypeParam> variables, List<Signature> parameters, Signature result,
                       List<Signature> exceptions, ClassDesc owner, List<Optional<ClassDesc>> casts, boolean castsResult) {
    ForwardedMethod {
        variables = List.copyOf(variables);
        parameters = List.copyOf(parameters);
        exceptions = List.copyOf(exceptions);
        casts = List.copyOf(casts);
    }
}

/** The routes of one controller, and the place of its declaration. */
record ControllerModel(BeanModel bean, Position position, List<RouteModel> routes) {
    private static final BinaryOperator<CodecModel> FIRST_IN_SOURCE = BinaryOperator.minBy(
            Comparator.comparing(codec -> codec.dependency().position(),
                    Comparator.comparingInt(Position::line).thenComparingInt(Position::offset)));

    ControllerModel { routes = List.copyOf(routes); }

    /** The codecs of the routes without repetition, in the order of their first use. */
    Collection<CodecModel> codecs() {
        Map<ClassDesc, CodecModel> codecs = new LinkedHashMap<>();
        routes.stream().flatMap(route -> route.codecs().stream())
                .forEach(codec -> codecs.merge(codec.type(), codec, FIRST_IN_SOURCE));
        return codecs.values();
    }
}

/** A codec, and the dependency at the annotation that names it. */
record CodecModel(ClassDesc type, Dependency dependency) {}

/** A route with the codecs that its annotations name, also if it does not need them. */
record RouteModel(String httpMethod, RoutePath path, String method, boolean isStatic, List<ParameterModel> parameters,
                  BodyConversion response, List<CodecModel> codecs) {
    RouteModel {
        parameters = List.copyOf(parameters);
        codecs = List.copyOf(codecs);
    }

    /** How the bodies of the request and of the response are converted. */
    Stream<BodyConversion> conversions() {
        return Stream.concat(parameters.stream().filter(ParameterModel.OfBody.class::isInstance)
                .map(parameter -> ((ParameterModel.OfBody) parameter).conversion()), Stream.of(response));
    }

    /** The parameters that receive a converted value, in their order. */
    List<ParameterModel.OfValue> values() {
        return parameters.stream().filter(ParameterModel.OfValue.class::isInstance).map(ParameterModel.OfValue.class::cast)
                .toList();
    }
}

/** What one parameter of a route receives. */
sealed interface ParameterModel {
    record OfRequest() implements ParameterModel {}

    /** The type is that in the source. */
    record OfBody(Signature declared, BodyConversion conversion) implements ParameterModel {}

    /** The converted value with this name in a part of the request. */
    record OfValue(RequestValue.Source source, String name, ComponentType type, Signature declared,
                   Optional<String> defaultText) implements ParameterModel {}
}

/** What happens between the bytes of a body and the value of a route. */
sealed interface BodyConversion {
    enum Raw implements BodyConversion { BYTES, TEXT }

    record ByCodec(CodecModel codec, BodyType type) implements BodyConversion {}

    /** Uses generated code. */
    record AsJson(JsonType type) implements BodyConversion {}
}

/** The type of a value, with its signature in class files if a class cannot represent it completely. */
record BodyType(ClassDesc erasure, Optional<Signature.RefTypeSig> signature) {}
