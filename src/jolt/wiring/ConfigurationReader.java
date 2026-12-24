package jolt.wiring;

import java.lang.annotation.Annotation;
import java.lang.classfile.AnnotationValue;
import java.lang.classfile.Signature;
import java.lang.classfile.Signature.ClassTypeSig;
import java.lang.classfile.Signature.TypeArg;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import javax.lang.model.SourceVersion;
import jolt.api.Config;
import jolt.api.Default;
import jolt.api.Service;
import jolt.config.SettingConverter;
import jolt.config.VariableName;
import jolt.model.SettingModel;
import jolt.spi.Setting;
import jolt.spi.Setting.Basic;
import jolt.spi.Setting.Shape;
import jolt.web.Controller;
import jolt.web.spi.RouteSource;

/** Reads and validates the configuration records of a module. */
final class ConfigurationReader {
    /** The JVM sets properties that begin with these, some of them only on some machines. */
    private static final Set<String> JVM_PREFIXES = Set.of("file", "ftp", "http", "https", "java", "jdk", "line", "native",
            "os", "path", "stderr", "stdin", "stdout", "sun", "user");
    private static final String FRAMEWORK_VARIABLES = "JOLT_";
    private static final ClassDesc OPTIONAL = Bytecode.typeOf(Optional.class);
    private static final Map<ClassDesc, Basic> OBJECTS = Map.of(ConstantDescs.CD_String, Basic.STRING,
            Bytecode.typeOf(Duration.class), Basic.DURATION, Bytecode.typeOf(Path.class), Basic.PATH,
            Bytecode.typeOf(URI.class), Basic.URI, Bytecode.typeOf(UUID.class), Basic.UUID);
    private static final Map<ClassDesc, Basic> PRIMITIVES = Map.of(ConstantDescs.CD_boolean, Basic.BOOLEAN,
            ConstantDescs.CD_int, Basic.INT, ConstantDescs.CD_long, Basic.LONG, ConstantDescs.CD_double, Basic.DOUBLE);
    private static final Map<ClassDesc, Basic> WRAPPERS = Map.of(ConstantDescs.CD_Boolean, Basic.BOOLEAN,
            ConstantDescs.CD_Integer, Basic.INT, ConstantDescs.CD_Long, Basic.LONG, ConstantDescs.CD_Double, Basic.DOUBLE);

    private final ClassFinder classes;
    private final TypeRules rules;
    private final PositionReader positions;
    private final ModuleErrors errors;

    ConfigurationReader(ClassFinder classes, TypeRules rules, PositionReader positions, ModuleErrors errors) {
        this.classes = classes;
        this.rules = rules;
        this.positions = positions;
        this.errors = errors;
    }

    List<ConfigurationModel> read(List<CompiledClass> ownClasses) {
        List<ConfigurationModel> records = new ArrayList<>();
        for (CompiledClass type : ownClasses) {
            if (!type.has(Config.class)) {
                rejectDefaults(type);
                continue;
            }
            Optional<String> problem = problemWith(type);
            if (problem.isPresent()) errors.add(type, problem.get());
            else read(type).ifPresent(records::add);
        }
        return List.copyOf(records);
    }

    private void rejectDefaults(CompiledClass type) {
        type.components().stream().filter(component -> component.has(Default.class))
                .forEach(component -> errors.add(component, "@Default needs a record with @Config"));
    }

    private Optional<String> problemWith(CompiledClass type) {
        if (!type.isRecord()) return Optional.of("@Config can only be used on a record");
        for (Class<? extends Annotation> other : List.of(Service.class, Controller.class))
            if (type.has(other)) return Optional.of("a class cannot be both @Config and @" + other.getSimpleName());
        if (!type.isPublic()) return Optional.of("a configuration record must be public");
        if (!rules.isAccessible(type))
            return Optional.of("a configuration record must be accessible from the generated module bootstrap");
        if (type.isGeneric()) return Optional.of("a configuration record must not be generic");
        if (type.components().isEmpty()) return Optional.of("a configuration record must have at least one component");
        if (rules.isSubtype(type.type(), Bytecode.typeOf(RouteSource.class), type.binaryName()))
            return Optional.of("a configuration record cannot implement " + RouteSource.class.getName());
        return rules.problemWithSupertypes(type)
                .or(() -> problemWithPrefix(textOf(type, Config.class).orElseThrow()));
    }

    private static Optional<String> problemWithPrefix(String prefix) {
        String first = prefix.split("\\.", 2)[0];
        if (JVM_PREFIXES.contains(first))
            return Optional.of("the prefix must not begin with " + first + ", because the JVM sets properties that do");
        return SourceVersion.isName(prefix) && !prefix.contains("$") && !prefix.contains("_") ? Optional.empty()
                : Optional.of("the prefix must consist of Java identifiers without $ and _, joined by dots");
    }

    private Optional<ConfigurationModel> read(CompiledClass type) {
        String prefix = textOf(type, Config.class).orElseThrow();
        List<ComponentModel> components = type.components().stream()
                .flatMap(component -> read(component, prefix + "." + component.name()).stream()).toList();
        return components.size() < type.components().size() ? Optional.empty()
                : Optional.of(new ConfigurationModel(type, prefix, List.copyOf(rules.interfacesOf(type)), components));
    }

    private Optional<ComponentModel> read(CompiledComponent component, String key) {
        String variable = VariableName.of(key);
        if (variable.startsWith(FRAMEWORK_VARIABLES)) return error(component, "the variable " + variable + " belongs to Jolt");
        Optional<ComponentType> found = typeOf(component);
        if (found.isEmpty())
            return error(component, "a setting must be a String, boolean, int, long, double, Duration, Path, URI, UUID or"
                    + " enum, or a List or Optional of one of these");
        ComponentType type = found.get();
        Optional<CompiledClass> constants = type.constants();
        if (constants.isPresent() && !rules.isAccessible(constants.get()))
            return error(component, "the enum of a setting must be accessible from the generated module bootstrap");
        Optional<String> defaultText = textOf(component, Default.class);
        if (defaultText.isPresent() && type.shape() == Shape.OPTIONAL)
            return error(component, "an Optional cannot have a default");
        Optional<String> problem = defaultText.flatMap(text -> SettingConverter.problemWithDefault(
                type.settingOf(component.name()), text, constants.map(CompiledClass::enumConstants).orElse(List.of())));
        if (problem.isPresent()) return error(component, "the default of " + key + " " + problem.get());
        return Optional.of(new ComponentModel(component.name(), type, component.erasure(), defaultText,
                new SettingModel(key, variable, positions.nameOf(component))));
    }

    private Optional<ComponentModel> error(CompiledComponent component, String message) {
        errors.add(component, message);
        return Optional.empty();
    }

    /** Nothing if a component cannot have its type. */
    Optional<ComponentType> typeOf(CompiledComponent component) {
        return typeOf(component.type(), component.erasure(), component.owner().binaryName());
    }

    /** Nothing if a setting or request value cannot have the type, which the user names. */
    Optional<ComponentType> typeOf(Signature type, ClassDesc erasure, String user) {
        Basic primitive = PRIMITIVES.get(erasure);
        if (primitive != null) return Optional.of(new ComponentType(primitive, Optional.empty(), Shape.ONE));
        if (!(type instanceof ClassTypeSig declared)) return Optional.empty();
        if (declared.typeArgs().isEmpty()) return typeOf(declared.classDesc(), Shape.ONE, user);
        Optional<Shape> shape = declared.classDesc().equals(ConstantDescs.CD_List) ? Optional.of(Shape.LIST)
                : declared.classDesc().equals(OPTIONAL) ? Optional.of(Shape.OPTIONAL) : Optional.empty();
        return shape.flatMap(container -> elementOf(declared).flatMap(element -> typeOf(element, container, user)));
    }

    /** The type argument, if it is a class without type arguments. */
    private static Optional<ClassDesc> elementOf(ClassTypeSig container) {
        return Stream.of(container.typeArgs().getFirst())
                .filter(argument -> !TypeRules.isWildcard(argument))
                .map(argument -> (Signature) ((TypeArg.Bounded) argument).boundType())
                .filter(ClassTypeSig.class::isInstance).map(ClassTypeSig.class::cast)
                .filter(element -> element.typeArgs().isEmpty()).map(ClassTypeSig::classDesc).findFirst();
    }

    private Optional<ComponentType> typeOf(ClassDesc type, Shape shape, String user) {
        Basic basic = shape == Shape.ONE ? OBJECTS.get(type) : OBJECTS.getOrDefault(type, WRAPPERS.get(type));
        if (basic != null) return Optional.of(new ComponentType(basic, Optional.empty(), shape));
        CompiledClass declared = classes.find(type, user);
        return declared.isEnum() ? Optional.of(new ComponentType(
                new Setting.Constants(declared.binaryName(), () -> { throw new IllegalStateException("not loaded"); }),
                Optional.of(declared), shape)) : Optional.empty();
    }

    private static Optional<String> textOf(Declaration declaration, Class<? extends Annotation> annotation) {
        return declaration.valueOf(annotation).map(value -> ((AnnotationValue.OfString) value).stringValue());
    }
}
