package jolt.wiring;

import java.lang.classfile.Signature.TypeParam;
import java.lang.constant.ClassDesc;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import jolt.model.ModuleModel;
import jolt.source.JavaText;
import jolt.spi.Dependencies;
import jolt.spi.ModuleBootstrap;
import jolt.spi.ModuleContext;
import jolt.spi.Setting;
import jolt.spi.Settings;

/** Generates the class that creates and connects the objects of a module with direct calls. */
final class BootstrapGenerator {
    private final GeneratedSource source;
    private final RouteGenerator routes;
    private final JsonGenerator json;
    private final List<GeneratedObject> objects;
    private final ModuleModel model;
    /** The interface for each generated class, by the text that selects the implementation. */
    private final Map<String, ReferenceModel> references = new LinkedHashMap<>();

    BootstrapGenerator(String module, String mainPackage, ClassFinder classes, List<ConfigurationModel> configurations, List<ResourceModel> resources,
                       List<BeanModel> beans, List<ControllerModel> controllers, Map<JsonType.OfRecord, List<JsonComponent>> jsonRecords) {
        this.source = new GeneratedSource(mainPackage, ModuleModel.BOOTSTRAP, classes);
        this.json = new JsonGenerator(jsonRecords, source);
        this.routes = new RouteGenerator(module, controllers, json, source);
        this.objects = Stream.of(configurations.stream(), resources.stream(), beans.stream().map(BeanModel::object),
                routes.objects().stream()).<GeneratedObject>flatMap(part -> part).toList();
        this.model = new ModuleModel(module, mainPackage, objects.stream().map(GeneratedObject::model).toList());
    }

    /** The objects that the generated classes declare or create. */
    ModuleModel model() { return model; }

    /** The sources by the binary names of their classes. */
    Map<String, String> generate(Wiring wiring) {
        if (wiring == Wiring.DEVELOPMENT) {
            objects.stream().flatMap(BootstrapGenerator::dependenciesOf).forEach(this::addReference);
            references.values().forEach(reference -> source.reserve(reference.hiddenNames()));
        }
        // Of two types with the same simple name, the first is imported.
        typesInExpressions().filter(source::hidesPackageOf).forEach(source::nameOf);
        source.add("private " + source.className() + "() {}");
        switch (wiring) {
            case DEVELOPMENT -> addDeclarations();
            case RELEASE -> addFactories();
        }
        int number = 0;
        for (ReferenceModel reference : references.values()) source.add(classOf(reference, "JoltReference" + number++));
        routes.addClasses();
        json.addClasses();
        return Map.of(source.binaryName(), source.write("public final"));
    }

    /** The types of the application on which generated code calls a static method. */
    private Stream<ClassDesc> typesInExpressions() {
        return Stream.concat(routes.typesInExpressions(), objects.stream().flatMap(object -> switch (object) {
            case ResourceModel resource -> Stream.of(resource.method().owner().type());
            case ConfigurationModel configuration -> configuration.components().stream().flatMap(component ->
                    component.type().constants().stream()).map(CompiledClass::type);
            case ConstructedObject _ -> Stream.empty();
        }));
    }

    private static Stream<DependencyModel> dependenciesOf(GeneratedObject object) {
        return switch (object) {
            case ConstructedObject constructed -> constructed.dependencies().stream();
            case ResourceModel resource -> resource.dependencies().stream();
            case ConfigurationModel _ -> Stream.empty();
        };
    }

    private void addDeclarations() {
        String object = source.nameOf(Object.class);
        source.add("public static " + source.nameOf(ModuleBootstrap.class) + " create() { return " + source.className() + "::initialize; }");
        source.add("private static void initialize(" + source.nameOf(ModuleContext.class) + " context) {\n"
                + IntStream.range(0, objects.size()).mapToObj(index -> "    context.declare("
                        + JavaText.literal(objects.get(index).model().name()) + ", " + source.className() + "::" + ModuleModel.factoryOf(index)
                        + ");\n").collect(Collectors.joining()) + "}");
        for (int index = 0; index < objects.size(); index++)
            addFactory("private", index, source.nameOf(Dependencies.class) + " dependencies", "dependencies.settings()",
                    (_, dependency) -> fromContainer(dependency));
    }

    /** Public methods, whose parameters have types that every package can use. */
    private void addFactories() {
        for (int index = 0; index < objects.size(); index++) {
            List<DependencyModel> dependencies = dependenciesOf(objects.get(index)).toList();
            String parameters = objects.get(index) instanceof ConfigurationModel ? source.nameOf(Settings.class) + " settings"
                    : IntStream.range(0, dependencies.size()).mapToObj(number ->
                            (dependencies.get(number) instanceof DependencyModel.OnAll ? source.nameOf(List.class) + "<?>"
                                    : source.nameOf(Object.class)) + " dependency" + number).collect(Collectors.joining(", "));
            addFactory("public", index, parameters, "settings", (number, dependency) -> "(" + typeOf(dependency) + ") dependency" + number);
        }
    }

    /** The type of a parameter for a dependency. */
    private String typeOf(DependencyModel dependency) {
        return switch (dependency) {
            case DependencyModel.OnInterface(ReferenceModel reference, var _) -> source.nameOf(reference.signature());
            case DependencyModel.OnAll(ReferenceModel reference, var _) ->
                    source.nameOf(List.class) + "<" + source.nameOf(reference.signature()) + ">";
            case DependencyModel.OnClass _, DependencyModel.OnResource _, DependencyModel.OnDirect _ -> source.nameOf(dependency.parameterType());
        };
    }

    /**
     * The index is that in the model. The called code can declare any exception, also one that others cannot name. The function gives the
     * expression for a dependency with its index among all.
     */
    private void addFactory(String access, int index, String parameters, String settings, BiFunction<Integer, DependencyModel, String> dependency) {
        GeneratedObject object = objects.get(index);
        source.add(access + " static " + source.nameOf(Object.class) + " " + ModuleModel.factoryOf(index) + "(" + parameters + ") throws "
                + source.nameOf(Throwable.class) + " {\n    return " + switch (object) {
                    case ConstructedObject constructed -> "new " + nameOf(constructed) + "("
                            + GeneratedSource.arguments(arguments(constructed.arguments(), dependency)) + ")";
                    case ResourceModel resource -> source.nameOf(Objects.class) + ".requireNonNull("
                            + source.nameOf(resource.method().owner().type()) + "." + resource.method().name() + "("
                            + GeneratedSource.arguments(arguments(resource.dependencies(), dependency)) + "),\n        "
                            + JavaText.literal("the resource " + resource.model().name() + " is null; a @Provides method must return an object") + ")";
                    case ConfigurationModel configuration -> create(configuration, settings, "construct" + index);
                } + ";\n}");
        if (object instanceof ConfigurationModel configuration) source.add("private static " + source.nameOf(Object.class) + " construct" + index
                + "(" + source.nameOf(Object.class) + "[] values) {\n    return new " + source.nameOf(configuration.origin().type()) + "("
                + GeneratedSource.arguments(IntStream.range(0, configuration.components().size()).mapToObj(number ->
                        "(" + source.nameOf(configuration.components().get(number).declared()) + ") values[" + number + "]").toList()) + ");\n}");
    }

    private String nameOf(ConstructedObject object) {
        String generated = source.binaryName() + "$";
        String name = object.model().name();
        return name.startsWith(generated) ? name.substring(generated.length()) : source.nameOf(object.type());
    }

    private List<String> arguments(List<? extends ArgumentModel> arguments, BiFunction<Integer, DependencyModel, String> dependency) {
        List<String> texts = new ArrayList<>();
        int number = 0;
        for (ArgumentModel argument : arguments)
            texts.add(switch (argument) {
                case ArgumentModel.Codec(JsonType type) -> json.codec(type);
                case DependencyModel found -> dependency.apply(number++, found);
            });
        return texts;
    }

    /** Leaves reading, conversion and errors to the settings. */
    private String create(ConfigurationModel configuration, String settings, String constructor) {
        return settings + ".create(" + JavaText.literal(configuration.prefix()) + ", " + JavaText.literal(configuration.origin().binaryName())
                + ", new " + source.nameOf(Setting.class) + "[] {\n" + configuration.components().stream().map(component -> "            "
                        + SettingGenerator.create(source, component.name(), component.type(), component.defaultText()) + ",\n")
                .collect(Collectors.joining()) + "        }, " + source.className() + "::" + constructor + ")";
    }

    private String fromContainer(DependencyModel dependency) {
        return switch (dependency) {
            case DependencyModel.OnClass(ClassDesc type, var _) -> "dependencies.require(" + source.nameOf(type) + ".class)";
            case DependencyModel.OnInterface(ReferenceModel reference, var _) -> "(" + typeOf(dependency) + ") new " + classNameOf(reference)
                    + "(dependencies.reference(" + JavaText.literal(reference.text()) + "))";
            case DependencyModel.OnResource(var _, var selected) ->
                    "(" + typeOf(dependency) + ") dependencies.resource(" + JavaText.literal(selected.type()) + ")";
            case DependencyModel.OnDirect(var _, var selected) ->
                    "(" + typeOf(dependency) + ") dependencies.implementation(" + JavaText.literal(selected.type()) + ")";
            case DependencyModel.OnAll(ReferenceModel reference, var _) -> "dependencies.<" + source.nameOf(reference.signature())
                    + ">references(" + JavaText.literal(reference.text()) + ", " + classNameOf(reference) + "::new)";
        };
    }

    private void addReference(DependencyModel dependency) {
        switch (dependency) {
            case DependencyModel.OnClass _, DependencyModel.OnResource _, DependencyModel.OnDirect _ -> {}
            case DependencyModel.OnInterface(ReferenceModel reference, var _) -> references.putIfAbsent(reference.text(), reference);
            case DependencyModel.OnAll(ReferenceModel reference, var _) -> references.putIfAbsent(reference.text(), reference);
        }
    }

    private String classNameOf(ReferenceModel reference) {
        return "JoltReference" + List.copyOf(references.keySet()).indexOf(reference.text());
    }

    /**
     * A class that passes every call to the current implementation, which can change after a reload. It implements the interface without
     * type arguments, because these can make two of its methods equal, which no class could then implement.
     */
    private String classOf(ReferenceModel reference, String name) {
        String supplier = source.nameOf(Supplier.class) + "<?>";
        return "static final class " + name + " implements " + source.nameOf(reference.type()) + " {\n"
                + "    private final " + supplier + " implementation;\n\n"
                + "    " + name + "(" + supplier + " implementation) { this.implementation = implementation; }\n\n"
                + reference.methods().stream().map(method -> GeneratedSource.indented(1, forward(method)) + "\n")
                        .collect(Collectors.joining("\n")) + "}";
    }

    private String forward(ForwardedMethod method) {
        List<Integer> parameters = IntStream.range(0, method.parameters().size()).boxed().toList();
        String result = source.nameOf(method.result());
        String call = (method.castsResult() ? "(" + result + ") " : "") + "((" + source.nameOf(method.owner()) + ") implementation.get())."
                + typeList(method.variables().stream().map(TypeParam::identifier)) + method.name() + "(" + parameters.stream()
                        .map(index -> method.casts().get(index).map(type -> "(" + source.nameOf(type) + ") ").orElse("") + "argument" + index)
                        .collect(Collectors.joining(", ")) + ")";
        String variables = typeList(method.variables().stream().map(variable -> variable.identifier() + " extends "
                + TypeVariables.boundsOf(variable).stream().map(source::nameOf).collect(Collectors.joining(" & "))));
        return source.overrideAnnotation() + " public " + (variables.isEmpty() ? "" : variables + " ") + result + " " + method.name() + "("
                + parameters.stream().map(index -> source.nameOf(method.parameters().get(index)) + " argument" + index)
                        .collect(Collectors.joining(", ")) + ")"
                + (method.exceptions().isEmpty() ? "" : method.exceptions().stream().map(source::nameOf)
                        .collect(Collectors.joining(", ", " throws ", "")))
                + " { " + (result.equals("void") ? "" : "return ") + call + "; }";
    }

    /** Type variables or arguments, or nothing if there are none. */
    private static String typeList(Stream<String> types) {
        List<String> all = types.toList();
        return all.isEmpty() ? "" : "<" + String.join(", ", all) + ">";
    }
}
