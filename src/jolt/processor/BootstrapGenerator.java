package jolt.processor;

import javax.annotation.processing.Filer;
import javax.annotation.processing.Generated;
import javax.lang.model.element.Element;
import javax.tools.JavaFileObject;
import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/** Renders the validated application model as direct Java wiring code. */
final class BootstrapGenerator {
    private static final String GENERATED_CLASS = "JoltModuleBootstrap";

    private final Filer filer;
    private final String processorName;

    BootstrapGenerator(Filer filer, String processorName) {
        this.filer = filer;
        this.processorName = processorName;
    }

    void generate(String module, List<BeanModel> beans) throws IOException {
        JavaFileObject source = filer.createSourceFile(
                module + "." + GENERATED_CLASS,
                beans.stream().map(BeanModel::origin).toArray(Element[]::new));
        try (Writer writer = source.openWriter()) {
            writer.write(render(module, beans));
        }
    }

    private String render(String module, List<BeanModel> beans) {
        StringBuilder source = new StringBuilder();
        source.append("package ").append(module).append(";\n\n")
                .append('@').append(Generated.class.getName()).append("(\"")
                .append(processorName).append("\")\n")
                .append("public final class ").append(GENERATED_CLASS).append(" {\n")
                .append("  private ").append(GENERATED_CLASS).append("() {}\n")
                .append("  public static jolt.spi.ModuleBootstrap create() {\n")
                .append("    return context -> {\n");

        Map<ReferenceModel, String> references = referenceClasses(beans);
        beans.forEach(bean -> appendBean(source, bean, references));
        beans.stream().filter(bean -> !bean.routes().isEmpty()).forEach(bean -> appendRoutes(source, bean));

        source.append("    };\n")
                .append("  }\n")
                .append("  public static void model_").append(modelHash(beans)).append("() {}\n");
        references.forEach((reference, name) -> appendReference(source, reference, name));
        return source.append("}\n").toString();
    }

    /** Names one generated class for each distinct interface to which the constructors need references. */
    private static Map<ReferenceModel, String> referenceClasses(List<BeanModel> beans) {
        Map<ReferenceModel, String> classes = new LinkedHashMap<>();
        for (BeanModel bean : beans)
            for (DependencyModel dependency : bean.dependencies())
                switch (dependency) {
                    case DependencyModel.OnClass ignored -> {}
                    case DependencyModel.OnDirect ignored -> {}
                    case DependencyModel.OnInterface(ReferenceModel reference) ->
                            classes.putIfAbsent(reference, "Reference" + classes.size());
                    case DependencyModel.OnAll(ReferenceModel reference) ->
                            classes.putIfAbsent(reference, "Reference" + classes.size());
                }
        return classes;
    }

    private static void appendBean(StringBuilder source, BeanModel bean, Map<ReferenceModel, String> references) {
        String interfaces = bean.interfaces().stream().map(type -> "\"" + type + "\"")
                .collect(Collectors.joining(", ", "java.util.List.of(", ")"));
        String declared = bean.dependencies().stream()
                .map(dependency -> switch (dependency) {
                    case DependencyModel.OnClass(String type) ->
                            "new jolt.spi.Dependency.OnClass(" + type + ".class)";
                    case DependencyModel.OnInterface(ReferenceModel reference) ->
                            "new jolt.spi.Dependency.OnInterface(\"" + reference.type() + "\")";
                    case DependencyModel.OnDirect(String type) ->
                            "new jolt.spi.Dependency.OnDirect(\"" + type + "\")";
                    case DependencyModel.OnAll(ReferenceModel reference) ->
                            "new jolt.spi.Dependency.OnAll(\"" + reference.type() + "\")";
                })
                .collect(Collectors.joining(", ", "java.util.List.of(", ")"));
        String arguments = bean.dependencies().stream()
                .map(dependency -> switch (dependency) {
                    case DependencyModel.OnClass(String type) -> "dependencies.require(" + type + ".class)";
                    case DependencyModel.OnInterface(ReferenceModel reference) ->
                            "new " + references.get(reference) + "(dependencies.reference(\"" + reference.type() + "\"))";
                    case DependencyModel.OnDirect(String type) -> "dependencies.implementation(\"" + type + "\")";
                    case DependencyModel.OnAll(ReferenceModel reference) -> "dependencies.<" + reference.type()
                            + ">references(\"" + reference.type() + "\", " + references.get(reference) + "::new)";
                })
                .collect(Collectors.joining(", "));
        source.append("      context.declare(").append(bean.typeName()).append(".class,\n          ")
                .append(interfaces).append(",\n          ").append(declared)
                .append(",\n          dependencies -> new ").append(bean.typeName())
                .append('(').append(arguments).append("));\n");
    }

    /** A class that passes every call to the current implementation, which can change after a reload. */
    private static void appendReference(StringBuilder source, ReferenceModel reference, String name) {
        String supplier = "java.util.function.Supplier<" + reference.type() + ">";
        source.append("  private static final class ").append(name).append(" implements ")
                .append(reference.type()).append(" {\n")
                .append("    private final ").append(supplier).append(" implementation;\n")
                .append("    private ").append(name).append('(').append(supplier)
                .append(" implementation) { this.implementation = implementation; }\n")
                .append("    @java.lang.Override public java.lang.String toString() { return implementation.get().toString(); }\n");
        reference.methods().forEach(method -> appendForwarding(source, method));
        source.append("  }\n");
    }

    private static void appendForwarding(StringBuilder source, ForwardingMethod method) {
        List<String> arguments = IntStream.range(0, method.parameterTypes().size()).mapToObj(i -> "p" + i).toList();
        String parameters = IntStream.range(0, arguments.size())
                .mapToObj(i -> method.parameterTypes().get(i) + " " + arguments.get(i))
                .collect(Collectors.joining(", "));
        source.append("    @java.lang.Override public ")
                .append(typeList(method, type -> type.name() + " extends " + String.join(" & ", type.bounds())))
                .append(' ').append(method.returnType()).append(' ').append(method.name()).append('(').append(parameters).append(')');
        if (!method.exceptions().isEmpty())
            source.append(" throws ").append(String.join(", ", method.exceptions()));
        source.append(" { ").append(method.returnType().equals("void") ? "" : "return ")
                .append("implementation.get().").append(typeList(method, TypeParameter::name)).append(method.name())
                .append('(').append(String.join(", ", arguments)).append("); }\n");
    }

    private static String typeList(ForwardingMethod method, Function<TypeParameter, String> text) {
        if (method.typeParameters().isEmpty()) return "";
        return method.typeParameters().stream().map(text).collect(Collectors.joining(", ", "<", ">"));
    }

    private static void appendRoutes(StringBuilder source, BeanModel controller) {
        Map<String, String> codecs = new LinkedHashMap<>();
        for (RouteModel route : controller.routes())
            Stream.of(route.consumesCodec(), route.producesCodec()).filter(Objects::nonNull)
                    .forEach(codec -> codecs.putIfAbsent(codec, "codec" + codecs.size()));
        source.append("      context.declareRoutes(").append(controller.typeName()).append(".class, ")
                .append(classList(codecs.keySet())).append(", controller -> {\n");
        codecs.forEach((type, variable) -> source.append("        ").append(type).append(' ').append(variable)
                .append(" = context.require(").append(type).append(".class);\n"));
        controller.routes().forEach(route -> appendRoute(source, route, codecs));
        source.append("      });\n");
    }

    private static void appendRoute(StringBuilder source, RouteModel route, Map<String, String> codecs) {
        String arguments = route.parameters().stream()
                .map(parameter -> routeArgument(parameter, codecs.get(route.consumesCodec())))
                .collect(Collectors.joining(", "));
        String invocation = "controller." + route.method() + "(" + arguments + ")";
        String response = route.responseBodyType() == null ? invocation
                : "context.encode(request, () -> " + invocation + ", "
                + codecs.get(route.producesCodec()) + ", "
                + typeExpression(route.responseBodyType()) + ")";
        source.append("        context.route(\"").append(route.httpMethod()).append("\", \"")
                .append(escape(route.path())).append("\", request -> ").append(response).append(");\n");
    }

    private static String classList(Collection<String> types) {
        return types.stream().map(type -> type + ".class")
                .collect(Collectors.joining(", ", "java.util.List.of(", ")"));
    }

    private static String routeArgument(ParameterModel parameter, String consumes) {
        return switch (parameter.kind()) {
            case REQUEST -> "request";
            case RAW_BYTES -> "request.body()";
            case RAW_STRING -> "request.bodyText()";
            case TYPED_BODY -> "(" + parameter.type() + ") context.decode(request, "
                    + consumes + ", " + typeExpression(parameter.type()) + ")";
        };
    }

    private static String typeExpression(String type) {
        if (!type.contains("<") && !type.contains("?") && !type.contains(" ")) return type + ".class";
        return "new jolt.api.TypeRef<" + type + ">() {}.type()";
    }

    private static String modelHash(List<BeanModel> beans) {
        String model = beans.stream().map(BeanModel::fingerprint).collect(Collectors.joining("\n"));
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(model.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
