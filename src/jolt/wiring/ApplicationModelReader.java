package jolt.wiring;

import java.lang.classfile.Signature;
import java.lang.classfile.Signature.ClassTypeSig;
import java.lang.classfile.Signature.TypeArg;
import java.lang.classfile.Signature.TypeVarSig;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import jolt.api.Config;
import jolt.api.Direct;
import jolt.api.Service;
import jolt.model.Dependency;
import jolt.web.Controller;

/** Reads and validates the objects of a module: their classes, interfaces and constructor dependencies. */
final class ApplicationModelReader {
    private final ModuleErrors errors;
    private final TypeRules rules;
    private final ReferenceReader references;
    private final ConfigurationReader configurations;
    private final JsonTypeReader json;
    private final PositionReader positions;

    ApplicationModelReader(TypeRules rules, ReferenceReader references, ConfigurationReader configurations,
                           JsonTypeReader json, PositionReader positions, ModuleErrors errors) {
        this.rules = rules;
        this.references = references;
        this.configurations = configurations;
        this.json = json;
        this.positions = positions;
        this.errors = errors;
    }

    /** Models by the run-time names of their classes, first of all services and then of all controllers. */
    Map<String, BeanModel> read(List<CompiledClass> classes) {
        Map<String, BeanModel> beans = new LinkedHashMap<>();
        // A configuration with a second role is already reported.
        List<CompiledClass> others = classes.stream().filter(type -> !type.has(Config.class)).toList();
        collect(others.stream().filter(type -> type.has(Service.class)).toList(), beans);
        collect(others.stream().filter(type -> type.has(Controller.class)).toList(), beans);
        return Collections.unmodifiableMap(beans);
    }

    private void collect(List<CompiledClass> classes, Map<String, BeanModel> beans) {
        for (CompiledClass type : classes) {
            Optional<String> problem = problemWith(type);
            if (problem.isPresent()) {
                errors.add(type, problem.get());
                continue;
            }
            if (beans.containsKey(type.binaryName())) {
                errors.add(type, "a class cannot be both @Service and @Controller");
                continue;
            }
            Optional<String> unclear = rules.problemWithSupertypes(type);
            if (unclear.isPresent()) {
                errors.add(type, unclear.get());
                continue;
            }
            List<ArgumentModel> arguments = constructorArguments(type);
            if (arguments == null) continue;
            beans.put(type.binaryName(), new BeanModel(type, List.copyOf(rules.interfacesOf(type)), arguments));
        }
    }

    private Optional<String> problemWith(CompiledClass type) {
        if (!type.isOrdinary()) return Optional.of("Jolt beans must be concrete classes");
        if (type.isAbstract() || !type.isPublic()) return Optional.of("Jolt beans must be public, concrete classes");
        if (type.isInner()) return Optional.of("Jolt beans must not be inner classes; declare the class static");
        return rules.isAccessible(type) ? Optional.empty()
                : Optional.of("Jolt beans must be accessible from the generated module bootstrap");
    }

    /** Returns null after reporting why the objects of the class cannot be created. */
    private List<ArgumentModel> constructorArguments(CompiledClass type) {
        List<CompiledMethod> constructors = type.constructors();
        if (constructors.size() != 1) {
            errors.add(type, "Jolt beans must declare exactly one constructor");
            return null;
        }
        CompiledMethod constructor = constructors.getFirst();
        if (!constructor.isPublic()) {
            errors.add(constructor, "the Jolt bean constructor must be public");
            return null;
        }
        TypeVariables variables = TypeVariables.of(constructor);
        List<ArgumentModel> arguments = new ArrayList<>();
        for (CompiledParameter parameter : constructor.parameters()) {
            ArgumentModel argument = parameter.erasure().equals(ArgumentModel.Codec.TYPE) && !parameter.has(Direct.class)
                    ? codecOf(parameter) : dependencyOf(parameter, variables);
            if (argument == null) return null;
            arguments.add(argument);
        }
        return arguments;
    }

    /** Returns null after reporting why no codec can be generated. */
    private ArgumentModel codecOf(CompiledParameter parameter) {
        Optional<Signature> converted = argumentOf(parameter.type()).filter(TypeRules::isConcrete);
        if (converted.isEmpty()) {
            errors.add(parameter, "a JsonCodec needs a type argument without wildcards and type variables");
            return null;
        }
        try {
            return new ArgumentModel.Codec(json.read(converted.get(), parameter.method().owner().binaryName()));
        } catch (JsonTypeReader.UnsupportedTypeException e) {
            errors.add(parameter, e.getMessage());
            return null;
        }
    }

    /** Returns null after reporting why no object can be selected. */
    DependencyModel dependencyOf(CompiledParameter parameter, TypeVariables variables) {
        String user = parameter.method().owner().binaryName();
        ClassDesc erasure = parameter.erasure();
        if (parameter.has(Direct.class)) return directDependencyOf(parameter);
        if (!rules.isInterface(erasure, user)) {
            if (!rules.isAccessible(erasure, user)) {
                errors.add(parameter, "an injected class must be accessible from the generated module bootstrap");
                return null;
            }
            if (!satisfiesBounds(erasure, parameter.type(), variables, user)) {
                errors.add(parameter, "an injected class must satisfy all bounds of its type variable");
                return null;
            }
            if (!(parameter.type() instanceof TypeVarSig) && rules.canBeResource(erasure, user)
                    && rules.isGeneric(erasure, user))
                return references.canSelect(parameter, "class") ? new DependencyModel.OnResource(erasure,
                        dependency(Dependency.Kind.CLASS, TypeRules.nameOf(parameter.type()), parameter)) : null;
            return new DependencyModel.OnClass(erasure,
                    dependency(Dependency.Kind.CLASS, TypeRules.binaryNameOf(erasure), parameter));
        }
        Optional<Signature> element = listElement(parameter.type());
        if (element.isEmpty()) {
            ReferenceModel reference = references.read(parameter, parameter.type());
            return reference == null ? null : new DependencyModel.OnInterface(reference,
                    dependency(Dependency.Kind.INTERFACE, reference.text(), parameter));
        }
        if (!rules.isInterface(TypeRules.erasureOf(element.get(), variables), user)) {
            errors.add(parameter, "the element type of an injected list must be an interface");
            return null;
        }
        ReferenceModel reference = references.read(parameter, element.get());
        return reference == null ? null : new DependencyModel.OnAll(reference,
                dependency(Dependency.Kind.ALL, reference.text(), parameter));
    }

    /** The constructor accepts any object of the erased type, which is the first bound of a type variable. */
    private boolean satisfiesBounds(ClassDesc erasure, Signature declared, TypeVariables variables, String user) {
        if (declared instanceof TypeVarSig variable) {
            TypeVariables declaring = variables.declaring(variable.identifier());
            return declaring.boundsOf(variable.identifier()).stream()
                    .allMatch(bound -> satisfiesBounds(erasure, bound, declaring, user));
        }
        return rules.isSubtype(erasure, TypeRules.erasureOf(declared, variables), user);
    }

    private Dependency dependency(Dependency.Kind kind, String type, CompiledParameter parameter) {
        return new Dependency(kind, type, positions.typeOf(parameter), remedyFor(parameter));
    }

    private Dependency.Remedy remedyFor(CompiledParameter parameter) {
        String user = parameter.method().owner().binaryName();
        if (configurations.typeOf(parameter.type(), parameter.erasure(), user).isPresent()) return Dependency.Remedy.SETTING;
        return !(parameter.type() instanceof TypeVarSig) && rules.canBeResource(parameter.erasure(), user)
                ? Dependency.Remedy.RESOURCE : Dependency.Remedy.UNKNOWN;
    }

    private DependencyModel directDependencyOf(CompiledParameter parameter) {
        String user = parameter.method().owner().binaryName();
        if (!rules.isInterface(parameter.erasure(), user)) {
            errors.add(parameter, "@Direct needs an interface; the object of a class is always passed itself");
            return null;
        }
        if (isList(parameter.type())) {
            errors.add(parameter, "@Direct cannot be used on a list");
            return null;
        }
        if (!references.canSelect(parameter, "interface")) return null;
        return new DependencyModel.OnDirect(parameter.erasure(),
                dependency(Dependency.Kind.DIRECT, TypeRules.nameOf(parameter.type()), parameter));
    }

    private static boolean isList(Signature type) {
        return type instanceof ClassTypeSig declared && declared.classDesc().equals(ConstantDescs.CD_List);
    }

    /** The element type if the type is a List with one that is not a wildcard. */
    private static Optional<Signature> listElement(Signature type) {
        return isList(type) ? argumentOf(type) : Optional.empty();
    }

    /** The first type argument if there is one that is not a wildcard. */
    private static Optional<Signature> argumentOf(Signature type) {
        return type instanceof ClassTypeSig declared && declared.typeArgs().stream().findFirst().orElse(null) instanceof
                TypeArg.Bounded argument && !TypeRules.isWildcard(argument) ? Optional.of(argument.boundType()) : Optional.empty();
    }
}
