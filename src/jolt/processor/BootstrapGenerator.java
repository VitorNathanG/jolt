package jolt.processor;

import jolt.model.Dependency;
import jolt.model.ModuleModel;
import jolt.model.ObjectModel;

import javax.annotation.processing.Filer;
import javax.lang.model.element.Element;
import javax.tools.JavaFileObject;
import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/** Renders the validated application model as direct Java wiring code. */
final class BootstrapGenerator {
    static final String GENERATED_CLASS = "JoltModuleBootstrap";

    private final Filer filer;

    BootstrapGenerator(Filer filer) { this.filer = filer; }

    /** Returns the objects that the generated class declares. */
    ModuleModel generate(String module, List<BeanModel> beans, List<ControllerModel> controllers) throws IOException {
        RouteGenerator routes = new RouteGenerator(module, controllers);
        ModuleModel model = new ModuleModel(module,
                Stream.concat(beans.stream().map(BeanModel::object), routes.objects().stream()).toList());
        JavaFileObject source = filer.createSourceFile(
                module + "." + GENERATED_CLASS,
                beans.stream().map(BeanModel::origin).toArray(Element[]::new));
        try (Writer writer = source.openWriter()) {
            writer.write(render(model, beans, controllers, routes));
        }
        return model;
    }

    private static String render(ModuleModel model, List<BeanModel> beans, List<ControllerModel> controllers,
                                 RouteGenerator routes) {
        StringBuilder source = new StringBuilder();
        source.append("package ").append(model.module()).append(";\n\n")
                .append("public final class ").append(GENERATED_CLASS).append(" {\n")
                .append("  private ").append(GENERATED_CLASS).append("() {}\n")
                .append("  public static jolt.spi.ModuleBootstrap create() {\n")
                .append("    return context -> {\n");

        Map<ReferenceModel, String> references = referenceClasses(beans);
        beans.forEach(bean -> appendBean(source, bean, references));
        routes.appendDeclarations(source);

        source.append("    };\n")
                .append("  }\n")
                .append("  public static void model_").append(modelHash(model, controllers)).append("() {}\n");
        references.forEach((reference, name) -> appendReference(source, reference, name));
        routes.appendClasses(source);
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
                    case DependencyModel.OnInterface(ReferenceModel reference, var ignored) ->
                            classes.putIfAbsent(reference, "JoltReference" + classes.size());
                    case DependencyModel.OnAll(ReferenceModel reference, var ignored) ->
                            classes.putIfAbsent(reference, "JoltReference" + classes.size());
                }
        return classes;
    }

    private static void appendBean(StringBuilder source, BeanModel bean, Map<ReferenceModel, String> references) {
        String arguments = bean.dependencies().stream()
                .map(dependency -> switch (dependency) {
                    case DependencyModel.OnClass(String type, var ignored) ->
                            "dependencies.require(" + type + ".class)";
                    case DependencyModel.OnInterface(ReferenceModel reference, var ignored) ->
                            "new " + references.get(reference) + "(dependencies.reference(\"" + reference.type() + "\"))";
                    case DependencyModel.OnDirect(Dependency direct) ->
                            "dependencies.implementation(\"" + direct.type() + "\")";
                    case DependencyModel.OnAll(ReferenceModel reference, var ignored) -> "dependencies.<" + reference.type()
                            + ">references(\"" + reference.type() + "\", " + references.get(reference) + "::new)";
                })
                .collect(Collectors.joining(", "));
        source.append("      context.declare(").append(bean.typeName())
                .append(".class,\n          dependencies -> new ").append(bean.typeName())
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

    /** The comparison of two versions ignores method code, so a method name carries what that code depends on. */
    private static String modelHash(ModuleModel model, List<ControllerModel> controllers) {
        String text = Stream.concat(
                        model.objects().stream().map(ObjectModel::wiring),
                        controllers.stream().map(ControllerModel::fingerprint))
                .collect(Collectors.joining("\n"));
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
