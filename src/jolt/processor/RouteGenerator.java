package jolt.processor;

import jolt.model.Dependency;
import jolt.model.ModuleModel;
import jolt.model.ObjectModel;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/** Renders the routes of each controller as a nested class of the bootstrap, which is declared as an object. */
final class RouteGenerator {
    private final String module;
    private final List<ControllerModel> controllers;

    RouteGenerator(String module, List<ControllerModel> controllers) {
        this.module = module;
        this.controllers = controllers;
    }

    /** Each depends on its controller and the codecs of its routes, and implements nothing that others can ask for. */
    List<ObjectModel> objects() {
        List<ObjectModel> objects = new ArrayList<>();
        for (ControllerModel controller : controllers) {
            String origin = controller.bean().binaryName();
            Dependency onController = new Dependency(Dependency.Kind.CLASS, origin, controller.position());
            String type = ModuleModel.bootstrapOf(module) + "$" + className(objects.size());
            objects.add(new ObjectModel(type, origin, List.of(),
                    Stream.concat(Stream.of(onController), controller.codecs().stream().map(CodecModel::dependency))
                            .toList()));
        }
        return objects;
    }

    /** They follow those of the application, so that they do not change the order in which its objects are created. */
    void appendDeclarations(StringBuilder source) {
        for (int index = 0; index < controllers.size(); index++) {
            source.append("      context.declare(").append(className(index))
                    .append(".class,\n          dependencies -> new ").append(className(index))
                    .append(typesOf(controllers.get(index)).stream().map(type -> "dependencies.require(" + type + ".class)")
                            .collect(Collectors.joining(", ", "(", ")")))
                    .append(");\n");
        }
    }

    /** The indexes follow those of the application. */
    void appendFactories(StringBuilder source, int firstIndex) {
        for (int index = 0; index < controllers.size(); index++)
            BootstrapGenerator.appendFactory(source, firstIndex + index, className(index),
                    typesOf(controllers.get(index)).stream().map(BootstrapGenerator.FactoryParameter::object).toList());
    }

    void appendClasses(StringBuilder source) {
        for (int index = 0; index < controllers.size(); index++)
            appendClass(source, controllers.get(index), className(index));
    }

    /** The names of the controller and its codecs in generated code. */
    private static List<String> typesOf(ControllerModel controller) {
        return Stream.concat(Stream.of(controller.bean().typeName()), codecTypes(controller).stream()).toList();
    }

    private static List<String> codecTypes(ControllerModel controller) {
        return controller.codecs().stream().map(CodecModel::typeName).toList();
    }

    private static String className(int index) { return "JoltRoutes" + index; }

    private void appendClass(StringBuilder source, ControllerModel controller, String name) {
        List<String> codecs = codecTypes(controller);
        List<String> types = typesOf(controller);
        List<String> fields = Stream.concat(Stream.of("controller"),
                IntStream.range(0, codecs.size()).mapToObj(RouteGenerator::codecField)).toList();
        source.append("  private static final class ").append(name).append(" implements jolt.web.spi.RouteSource {\n");
        for (int i = 0; i < fields.size(); i++)
            source.append("    private final ").append(types.get(i)).append(' ').append(fields.get(i)).append(";\n");
        source.append("    private ").append(name).append(IntStream.range(0, fields.size())
                        .mapToObj(i -> types.get(i) + " " + fields.get(i)).collect(Collectors.joining(", ", "(", ")")))
                .append(" {\n");
        fields.forEach(field -> source.append("      this.").append(field).append(" = ").append(field).append(";\n"));
        source.append("    }\n")
                .append("    @java.lang.Override public java.lang.String module() { return \"").append(module)
                .append("\"; }\n")
                .append("    @java.lang.Override public void register(jolt.web.spi.RouteRegistry routes) {\n");
        controller.routes().forEach(route -> appendRoute(source, route, codecs));
        source.append("    }\n  }\n");
    }

    private static String codecField(int index) { return "codec" + index; }

    private static String codecField(CodecModel codec, List<String> codecs) {
        return codec == null ? null : codecField(codecs.indexOf(codec.typeName()));
    }

    private static void appendRoute(StringBuilder source, RouteModel route, List<String> codecs) {
        String arguments = route.parameters().stream()
                .map(parameter -> argument(parameter, codecField(route.consumesCodec(), codecs)))
                .collect(Collectors.joining(", "));
        String invocation = "controller." + route.method() + "(" + arguments + ")";
        String response = route.responseBodyType() == null ? invocation
                : "bodies.encode(request, () -> " + invocation + ", "
                + codecField(route.producesCodec(), codecs) + ", "
                + typeExpression(route.responseBodyType()) + ")";
        source.append("      routes.route(\"").append(route.httpMethod()).append("\", \"")
                .append(escape(route.path())).append("\", (request, bodies) -> ").append(response).append(");\n");
    }

    private static String argument(ParameterModel parameter, String consumes) {
        return switch (parameter.kind()) {
            case REQUEST -> "request";
            case RAW_BYTES -> "request.body()";
            case RAW_STRING -> "request.bodyText()";
            case TYPED_BODY -> "(" + parameter.type() + ") bodies.decode(request, "
                    + consumes + ", " + typeExpression(parameter.type()) + ")";
        };
    }

    private static String typeExpression(String type) {
        if (!type.contains("<") && !type.contains("?") && !type.contains(" ")) return type + ".class";
        return "new jolt.web.spi.TypeRef<" + type + ">() {}.type()";
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
