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
    private final Filer filer;
    private final Wiring wiring;

    BootstrapGenerator(Filer filer, Wiring wiring) {
        this.filer = filer;
        this.wiring = wiring;
    }

    /** Returns the objects that the generated class declares or creates. */
    ModuleModel generate(String module, List<BeanModel> beans, List<ControllerModel> controllers) throws IOException {
        RouteGenerator routes = new RouteGenerator(module, controllers);
        ModuleModel model = new ModuleModel(module,
                Stream.concat(beans.stream().map(BeanModel::object), routes.objects().stream()).toList());
        JavaFileObject source = filer.createSourceFile(
                ModuleModel.bootstrapOf(module),
                beans.stream().map(BeanModel::origin).toArray(Element[]::new));
        try (Writer writer = source.openWriter()) {
            writer.write(render(model, beans, controllers, routes));
        }
        return model;
    }

    private String render(ModuleModel model, List<BeanModel> beans, List<ControllerModel> controllers,
                          RouteGenerator routes) {
        StringBuilder source = new StringBuilder();
        source.append("package ").append(model.module()).append(";\n\n")
                .append("public final class ").append(ModuleModel.BOOTSTRAP).append(" {\n")
                .append("  private ").append(ModuleModel.BOOTSTRAP).append("() {}\n");
        switch (wiring) {
            case DEVELOPMENT -> appendDeclarations(source, model, beans, controllers, routes);
            case RELEASE -> appendFactories(source, beans, routes);
        }
        routes.appendClasses(source);
        return source.append("}\n").toString();
    }

    private static void appendDeclarations(StringBuilder source, ModuleModel model, List<BeanModel> beans,
                                           List<ControllerModel> controllers, RouteGenerator routes) {
        source.append("  public static jolt.spi.ModuleBootstrap create() {\n")
                .append("    return context -> {\n");

        Map<ReferenceModel, String> references = referenceClasses(beans);
        beans.forEach(bean -> appendBean(source, bean, references));
        routes.appendDeclarations(source);

        source.append("    };\n")
                .append("  }\n")
                .append("  public static void model_").append(modelHash(model, controllers)).append("() {}\n");
        references.forEach((reference, name) -> appendReference(source, reference, name));
    }

    /** The methods have the order and the indexes of the model. */
    private static void appendFactories(StringBuilder source, List<BeanModel> beans, RouteGenerator routes) {
        for (int index = 0; index < beans.size(); index++) {
            BeanModel bean = beans.get(index);
            appendFactory(source, index, bean.typeName(),
                    bean.dependencies().stream().map(BootstrapGenerator::factoryParameter).toList());
        }
        routes.appendFactories(source, beans.size());
    }

    private static FactoryParameter factoryParameter(DependencyModel dependency) {
        return switch (dependency) {
            case DependencyModel.OnClass(String type, var ignored) -> FactoryParameter.object(type);
            case DependencyModel.OnInterface(ReferenceModel reference, var ignored) ->
                    FactoryParameter.object(reference.type());
            case DependencyModel.OnDirect(Dependency direct) -> FactoryParameter.object(direct.type());
            case DependencyModel.OnAll(ReferenceModel reference, var ignored) -> FactoryParameter.list(reference.type());
        };
    }

    /** A parameter with a type that every package can use, and the type that the constructor needs. */
    record FactoryParameter(String declared, String required) {
        static FactoryParameter object(String type) { return new FactoryParameter("java.lang.Object", type); }

        static FactoryParameter list(String element) {
            return new FactoryParameter("java.util.List", "java.util.List<" + element + ">");
        }
    }

    /** A constructor can declare any exception, also one that other packages cannot name. */
    static void appendFactory(StringBuilder source, int index, String type, List<FactoryParameter> parameters) {
        source.append("  public static java.lang.Object ").append(ModuleModel.factoryOf(index))
                .append(IntStream.range(0, parameters.size()).mapToObj(i -> parameters.get(i).declared() + " p" + i)
                        .collect(Collectors.joining(", ", "(", ")")))
                .append(" throws java.lang.Throwable {\n    return new ").append(type)
                .append(IntStream.range(0, parameters.size())
                        .mapToObj(i -> "(" + parameters.get(i).required() + ") p" + i)
                        .collect(Collectors.joining(", ", "(", ")")))
                .append(";\n  }\n");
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
