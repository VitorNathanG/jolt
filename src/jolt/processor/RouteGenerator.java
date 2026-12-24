package jolt.processor;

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

    /** They follow those of the application, so that they do not change the order in which its objects are created. */
    void appendDeclarations(StringBuilder source) {
        for (int index = 0; index < controllers.size(); index++) {
            ControllerModel controller = controllers.get(index);
            List<String> types = Stream.concat(Stream.of(controller.typeName()), controller.codecs().stream()).toList();
            source.append("      context.declare(").append(controller.typeName()).append(".class, ")
                    .append(className(index)).append(".class,\n          java.util.List.of(),\n          ")
                    .append(types.stream().map(type -> "new jolt.spi.Dependency.OnClass(" + type + ".class)")
                            .collect(Collectors.joining(", ", "java.util.List.of(", ")")))
                    .append(",\n          dependencies -> new ").append(className(index))
                    .append(types.stream().map(type -> "dependencies.require(" + type + ".class)")
                            .collect(Collectors.joining(", ", "(", ")")))
                    .append(");\n");
        }
    }

    void appendClasses(StringBuilder source) {
        for (int index = 0; index < controllers.size(); index++)
            appendClass(source, controllers.get(index), className(index));
    }

    private static String className(int index) { return "JoltRoutes" + index; }

    private void appendClass(StringBuilder source, ControllerModel controller, String name) {
        List<String> codecs = controller.codecs();
        List<String> types = Stream.concat(Stream.of(controller.typeName()), codecs.stream()).toList();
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

    private static void appendRoute(StringBuilder source, RouteModel route, List<String> codecs) {
        String arguments = route.parameters().stream()
                .map(parameter -> argument(parameter, codecField(codecs.indexOf(route.consumesCodec()))))
                .collect(Collectors.joining(", "));
        String invocation = "controller." + route.method() + "(" + arguments + ")";
        String response = route.responseBodyType() == null ? invocation
                : "bodies.encode(request, () -> " + invocation + ", "
                + codecField(codecs.indexOf(route.producesCodec())) + ", "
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
