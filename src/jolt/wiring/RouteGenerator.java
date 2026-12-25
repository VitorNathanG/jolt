package jolt.wiring;

import java.lang.classfile.Signature;
import java.lang.constant.ClassDesc;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import jolt.json.JsonCodec;
import jolt.model.Dependency;
import jolt.model.ModuleModel;
import jolt.source.JavaText;
import jolt.web.HttpRequest;
import jolt.web.HttpResponse;
import jolt.web.spi.Bodies;
import jolt.web.spi.RequestValue;
import jolt.web.spi.RouteRegistry;
import jolt.web.spi.RouteSource;
import jolt.web.spi.TypeRef;

/** Generates a nested class with the routes of each controller, of which the bootstrap creates an object. */
final class RouteGenerator {
    /** The virtual machine allows 255 arguments. The constructor also has the new object and the controller. */
    private static final int MAXIMUM_CODECS = 253;

    private final String module;
    private final List<ControllerModel> controllers;
    private final JsonGenerator json;
    private final GeneratedSource source;
    /** The generated class for each type that no class represents, by its signature. */
    private final Map<String, String> types = new LinkedHashMap<>();

    RouteGenerator(String module, List<ControllerModel> controllers, JsonGenerator json, GeneratedSource source) {
        this.module = module;
        this.controllers = controllers;
        this.json = json;
        this.source = source;
    }

    /** Each depends on its controller and the codecs that the annotations of its routes name, and implements nothing that others can ask for. */
    List<ConstructedObject> objects() {
        List<ConstructedObject> objects = new ArrayList<>();
        for (ControllerModel controller : controllers) {
            String origin = controller.bean().binaryName();
            DependencyModel onController = new DependencyModel.OnClass(ClassDesc.of(origin),
                    new Dependency(Dependency.Kind.CLASS, origin, controller.position()));
            objects.add(ConstructedObject.of(ModuleModel.bootstrapOf(module) + "$" + className(objects.size()), origin, List.of(),
                    Stream.concat(Stream.of(onController), controller.codecs().stream().map(codec ->
                            new DependencyModel.OnClass(codec.type(), codec.dependency()))).toList()));
        }
        return objects;
    }

    /** The types of the application on which generated code calls a static method. */
    Stream<ClassDesc> typesInExpressions() {
        return controllers.stream().flatMap(controller -> Stream.concat(Stream.of(controller.bean().origin().type()),
                controller.routes().stream().flatMap(route -> route.values().stream())
                        .flatMap(value -> value.type().constants().stream()).map(CompiledClass::type)));
    }

    void addClasses() {
        for (int index = 0; index < controllers.size(); index++)
            source.add(new ControllerRoutes(className(index), controllers.get(index)).write());
        types.forEach((signature, name) -> source.add("""
                /** Only a subclass shows its type arguments at run time. */
                static final class %s extends %s<%s> {}"""
                .formatted(name, source.nameOf(TypeRef.class), source.nameOf(Signature.parseFrom(signature)))));
    }

    private static String className(int index) { return "JoltRoutes" + index; }

    /** The class for one controller. A method for each route calls the controller. */
    private final class ControllerRoutes {
        private final String self;
        private final String controller;
        private final List<RouteModel> routes;
        private final List<ClassDesc> codecs;

        ControllerRoutes(String self, ControllerModel model) {
            this.self = self;
            this.controller = source.nameOf(model.bean().origin().type());
            this.routes = model.routes();
            this.codecs = model.codecs().stream().map(CodecModel::type).toList();
        }

        String write() {
            if (codecs.size() > MAXIMUM_CODECS) throw new GeneratedSource.LimitException(source.binaryName() + "$" + self,
                    "the routes of a controller use " + codecs.size() + " codecs, but can use at most " + MAXIMUM_CODECS);
            List<String> types = Stream.concat(Stream.of(controller), codecs.stream().map(source::nameOf)).toList();
            List<String> names = Stream.concat(Stream.of("controller"),
                    IntStream.range(0, codecs.size()).mapToObj(index -> "codec" + index)).toList();
            List<Integer> all = IntStream.range(0, names.size()).boxed().toList();
            StringBuilder text = new StringBuilder("static final class " + self + " implements " + source.nameOf(RouteSource.class) + " {\n");
            all.forEach(index -> text.append("    private final ").append(types.get(index)).append(' ').append(names.get(index)).append(";\n"));
            text.append("\n    ").append(self).append('(')
                    .append(all.stream().map(index -> types.get(index) + " " + names.get(index)).collect(Collectors.joining(", "))).append(") {\n");
            names.forEach(name -> text.append("        this.").append(name).append(" = ").append(name).append(";\n"));
            String override = source.overrideAnnotation();
            text.append("    }\n\n    ").append(override).append(" public ").append(source.nameOf(String.class)).append(" module() { return ")
                    .append(JavaText.literal(module)).append("; }\n\n    ").append(override).append("\n    public void register(")
                    .append(source.nameOf(RouteRegistry.class)).append(" routes) {\n");
            for (int index = 0; index < routes.size(); index++)
                text.append(GeneratedSource.indented(2, register(routes.get(index), index))).append('\n');
            text.append("    }\n");
            for (int index = 0; index < routes.size(); index++) text.append("""

                        private %s<byte[]> handle%d(%s request, %s bodies, %s[] values) throws %s {
                            return %s;
                        }
                    """.formatted(source.nameOf(HttpResponse.class), index, source.nameOf(HttpRequest.class), source.nameOf(Bodies.class),
                    source.nameOf(Object.class), source.nameOf(Throwable.class), response(routes.get(index))));
            return text.append("}").toString();
        }

        private String register(RouteModel route, int index) {
            String value = source.nameOf(RequestValue.class);
            return "routes.route(" + GeneratedSource.arguments(List.of(JavaText.literal(route.httpMethod()),
                    JavaText.literal(route.path().toString()),
                    "new " + value + "[] {" + route.values().stream().map(found -> "new " + value + "(" + source.nameOf(found.source()) + ", "
                            + SettingGenerator.create(source, found.name(), found.type(), found.defaultText()) + ")")
                            .collect(Collectors.joining(", ")) + "}",
                    "this::handle" + index)) + ");";
        }

        /** Passes on the call of the route, which must not happen, nor a body be decoded, if the client rejects the answer. */
        private String response(RouteModel route) {
            String call = (route.isStatic() ? controller : "controller") + "." + route.method() + "("
                    + route.parameters().stream().map(parameter -> argument(parameter, route)).collect(Collectors.joining(", ")) + ")";
            return switch (route.response()) {
                case BodyConversion.Raw _ -> call;
                case BodyConversion.ByCodec(CodecModel codec, BodyType type) ->
                        "bodies.encode(request, () -> " + call + ", " + field(codec) + ", " + typeOf(type) + ")";
                case BodyConversion.AsJson(JsonType type) -> "bodies.writeJson(request, () -> " + call + ", ("
                        + source.nameOf(JsonCodec.class) + ") " + json.codec(type) + ")";
            };
        }

        private String argument(ParameterModel parameter, RouteModel route) {
            return switch (parameter) {
                case ParameterModel.OfRequest _ -> "request";
                case ParameterModel.OfValue value -> cast(value.declared(), "values[" + route.values().indexOf(value) + "]");
                case ParameterModel.OfBody body -> switch (body.conversion()) {
                    case BodyConversion.Raw.BYTES -> "request.body()";
                    case BodyConversion.Raw.TEXT -> "request.bodyText()";
                    case BodyConversion.ByCodec(CodecModel codec, BodyType type) ->
                            cast(body.declared(), "bodies.decode(request, " + field(codec) + ", " + typeOf(type) + ")");
                    case BodyConversion.AsJson(JsonType type) -> cast(body.declared(), "bodies.readJson(request, " + json.codec(type) + ")");
                };
            };
        }

        /** The type arguments select the method among overloads. */
        private String cast(Signature type, String value) { return "(" + source.nameOf(type) + ") " + value; }

        private String field(CodecModel codec) { return "codec" + codecs.indexOf(codec.type()); }

        private String typeOf(BodyType type) {
            return type.signature().map(signature -> "new " + types.computeIfAbsent(signature.signatureString(),
                    _ -> "JoltType" + types.size()) + "().type()").orElseGet(() -> source.nameOf(type.erasure()) + ".class");
        }
    }
}
