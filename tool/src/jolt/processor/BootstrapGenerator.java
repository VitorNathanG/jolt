package jolt.processor;

import javax.annotation.processing.Filer;
import javax.annotation.processing.Generated;
import javax.lang.model.element.Element;
import javax.tools.JavaFileObject;
import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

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

        Map<String, String> variables = new HashMap<>();
        for (int index = 0; index < beans.size(); index++)
            appendBean(source, beans.get(index), "bean" + index, variables);
        for (BeanModel bean : beans)
            bean.routes().forEach(route -> appendRoute(source, route, variables.get(bean.typeName()), variables));

        source.append("    };\n")
                .append("  }\n")
                .append("  public static void model_").append(modelHash(beans)).append("() {}\n")
                .append("}\n");
        return source.toString();
    }

    private static void appendBean(StringBuilder source, BeanModel bean, String variable,
                                   Map<String, String> variables) {
        String arguments = bean.dependencies().stream()
                .map(dependency -> variables.getOrDefault(dependency,
                        "context.require(" + dependency + ".class)"))
                .collect(Collectors.joining(", "));
        source.append("      ").append(bean.typeName()).append(' ').append(variable)
                .append(" = new ").append(bean.typeName()).append('(').append(arguments).append(");\n")
                .append("      context.export(").append(bean.typeName()).append(".class, ")
                .append(variable).append(");\n");
        variables.put(bean.typeName(), variable);
    }

    private static void appendRoute(StringBuilder source, RouteModel route, String variable,
                                     Map<String, String> variables) {
        String consumes = route.consumesCodec() == null ? null
                : beanReference(source, route.consumesCodec(), variables);
        String produces = route.producesCodec() == null ? null
                : beanReference(source, route.producesCodec(), variables);
        String arguments = route.parameters().stream()
                .map(parameter -> routeArgument(parameter, consumes))
                .collect(Collectors.joining(", "));
        String invocation = variable + "." + route.method() + "(" + arguments + ")";
        String response = route.responseBodyType() == null ? invocation
                : "context.encode(request, () -> " + invocation + ", "
                + produces + ", "
                + typeExpression(route.responseBodyType()) + ")";
        source.append("      context.route(\"").append(route.httpMethod()).append("\", \"")
                .append(escape(route.path())).append("\", request -> ").append(response).append(");\n");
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

    private static String beanReference(StringBuilder source, String type, Map<String, String> variables) {
        String existing = variables.get(type);
        if (existing != null) return existing;
        String variable = "bean" + variables.size();
        source.append("      ").append(type).append(' ').append(variable)
                .append(" = context.require(").append(type).append(".class);\n");
        variables.put(type, variable);
        return variable;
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
