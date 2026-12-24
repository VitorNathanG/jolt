package jolt.wiring;

import java.lang.constant.ClassDesc;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import jolt.api.Config;
import jolt.api.Direct;
import jolt.api.Kept;
import jolt.model.Dependency;
import jolt.model.ObjectModel;
import jolt.model.ObjectModel.SourceClass;

/** Reads and validates the methods of a module that open resources. */
final class ResourceReader {
    private final ClassFinder classes;
    private final TypeRules rules;
    private final ConfigurationReader configurations;
    private final PositionReader positions;
    private final ModuleErrors errors;

    ResourceReader(ClassFinder classes, TypeRules rules, ConfigurationReader configurations, PositionReader positions,
                   ModuleErrors errors) {
        this.classes = classes;
        this.rules = rules;
        this.configurations = configurations;
        this.positions = positions;
        this.errors = errors;
    }

    static boolean hasResources(CompiledClass type) {
        return type.methods().stream().anyMatch(method -> method.has(Kept.class));
    }

    List<ResourceModel> read(List<CompiledClass> ownClasses) {
        List<ResourceModel> resources = new ArrayList<>();
        for (CompiledClass type : ownClasses) {
            Set<String> names = new HashSet<>();
            for (CompiledMethod method : type.methods()) {
                if (!method.has(Kept.class)) continue;
                Optional<String> problem = names.add(method.name()) ? problemWith(method)
                        : Optional.of("a class cannot have two @Kept methods with the same name");
                if (problem.isPresent()) errors.add(method, problem.get());
                else read(method).ifPresent(resources::add);
            }
        }
        return List.copyOf(resources);
    }

    private Optional<String> problemWith(CompiledMethod method) {
        if (!method.isPublic() || !method.isStatic()) return Optional.of("a @Kept method must be public and static");
        if (!method.signature().typeParameters().isEmpty())
            return Optional.of("a @Kept method must not have type parameters");
        if (!rules.isAccessible(method.owner()))
            return Optional.of("the class of a @Kept method must be accessible from the generated module bootstrap");
        return rules.canBeResource(method.file().methodTypeSymbol().returnType(), method.owner().binaryName())
                ? Optional.empty()
                : Optional.of("the result of a @Kept method must be a public class or interface of the JDK without type"
                        + " parameters; an object of an application class would keep the classloader of its module");
    }

    private Optional<ResourceModel> read(CompiledMethod method) {
        CompiledClass owner = method.owner();
        List<DependencyModel> records = new ArrayList<>();
        Set<SourceClass> sources = new LinkedHashSet<>();
        sources.add(sourceClass(owner).orElseThrow());
        List<CompiledParameter> parameters = method.parameters();
        for (CompiledParameter parameter : parameters) {
            Optional<CompiledClass> record = recordOf(parameter);
            if (record.isEmpty()) continue;
            records.add(new DependencyModel.OnClass(parameter.erasure(), new Dependency(Dependency.Kind.CLASS,
                    record.get().binaryName(), positions.typeOf(parameter))));
            sourcesOf(record.get()).forEach(sources::add);
        }
        if (records.size() < parameters.size()) return Optional.empty();
        String name = owner.binaryName() + "#" + method.name();
        ClassDesc result = method.file().methodTypeSymbol().returnType();
        List<String> interfaces = rules.isInterface(result, owner.binaryName())
                ? List.of(classes.find(result, owner.binaryName()).qualifiedName()) : List.of();
        ObjectModel.Resource resource = new ObjectModel.Resource(TypeRules.binaryNameOf(result),
                records.stream().map(DependencyModel::dependency).toList(), List.copyOf(sources));
        return Optional.of(new ResourceModel(
                new ObjectModel(name, owner.binaryName(), interfaces, resource), method, records));
    }

    private Optional<CompiledClass> recordOf(CompiledParameter parameter) {
        if (parameter.has(Direct.class)) {
            errors.add(parameter, "@Direct cannot be used on a parameter of a @Kept method");
            return Optional.empty();
        }
        Optional<CompiledClass> record = parameter.erasure().isClassOrInterface()
                ? Optional.of(classes.find(parameter.erasure(), parameter.method().owner().binaryName()))
                        .filter(type -> type.isRecord() && type.has(Config.class)) : Optional.empty();
        if (record.isEmpty())
            errors.add(parameter, "a parameter of a @Kept method must be a record with @Config; a resource cannot use other"
                    + " objects");
        return record;
    }

    /** The record, and the enums whose constants its components can have. */
    private Stream<SourceClass> sourcesOf(CompiledClass record) {
        return Stream.concat(Stream.of(record), record.components().stream()
                        .flatMap(component -> configurations.typeOf(component).flatMap(ComponentType::constants).stream()))
                .flatMap(type -> sourceClass(type).stream());
    }

    /** Nothing for a class of the JDK or the framework. */
    private Optional<SourceClass> sourceClass(CompiledClass type) {
        return classes.moduleOf(type).map(module -> new SourceClass(module, type.binaryName()));
    }
}
