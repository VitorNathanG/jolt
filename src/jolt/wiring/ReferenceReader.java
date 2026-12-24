package jolt.wiring;

import java.lang.classfile.Signature;
import java.lang.classfile.Signature.ClassTypeSig;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;

/** Reads the interfaces that connect objects, and checks the types by which parameters of constructors select objects. */
final class ReferenceReader {
    private static final ForwardedMethod TO_STRING =
            new ForwardedMethod("toString", MethodTypeDesc.of(ConstantDescs.CD_String));
    /** A reference keeps the identity that Object gives to it. */
    private static final Set<ForwardedMethod> IDENTITY = Set.of(
            new ForwardedMethod("hashCode", MethodTypeDesc.of(ConstantDescs.CD_int)),
            new ForwardedMethod("equals", MethodTypeDesc.of(ConstantDescs.CD_boolean, ConstantDescs.CD_Object)));

    private final ClassFinder classes;
    private final TypeRules rules;
    private final ModuleErrors errors;

    ReferenceReader(ClassFinder classes, TypeRules rules, ModuleErrors errors) {
        this.classes = classes;
        this.rules = rules;
        this.errors = errors;
    }

    /** Returns null after reporting at the parameter why no reference to the interface can be generated. */
    ReferenceModel read(CompiledParameter parameter, Signature requested) {
        String user = parameter.method().owner().binaryName();
        if (requested instanceof ClassTypeSig declared && classes.find(declared.classDesc(), user).isSealed())
            return rejected(parameter, "a sealed interface cannot be injected");
        String problem = problemWith("interface", requested, user);
        if (problem != null) return rejected(parameter, problem);

        ClassTypeSig type = (ClassTypeSig) requested;
        Map<String, CompiledClass> interfaces = new LinkedHashMap<>();
        collectWithSuperinterfaces(classes.find(type.classDesc(), user), interfaces);
        List<CompiledMethod> declared = interfaces.values().stream().flatMap(found -> found.methods().stream())
                .filter(method -> !method.isStatic() && !method.isPrivate()).toList();
        if (declared.stream().anyMatch(method ->
                method.name().equals("finalize") && method.file().methodTypeSymbol().parameterCount() == 0))
            return rejected(parameter, "an interface that declares finalize() cannot be injected");
        return new ReferenceModel(TypeRules.nameOf(type), type.classDesc(), type, List.copyOf(forwarded(declared)));
    }

    /** Whether an object can be selected by the type, which is of the given kind. Reports at the parameter why not. */
    boolean canSelect(CompiledParameter parameter, String kind) {
        String problem = problemWith(kind, parameter.type(), parameter.method().owner().binaryName());
        if (problem != null) errors.add(parameter, problem);
        return problem == null;
    }

    private ReferenceModel rejected(CompiledParameter parameter, String problem) {
        errors.add(parameter, problem);
        return null;
    }

    private String problemWith(String kind, Signature type, String user) {
        if (!(type instanceof ClassTypeSig declared)) return "an injected " + kind + " must not be a type variable";
        if (declared.typeArgs().isEmpty()
                && !classes.find(declared.classDesc(), user).signature().typeParameters().isEmpty())
            return "an injected generic " + kind + " needs type arguments";
        if (declared.typeArgs().stream().anyMatch(TypeRules::isWildcard))
            return "a type argument of an injected " + kind + " must not be a wildcard";
        if (!TypeRules.isConcrete(type)) return "an injected " + kind + " must not contain unresolved type variables";
        if (!rules.isAccessible(type, user))
            return "an injected " + kind + " must be accessible from the generated module bootstrap";
        return null;
    }

    private void collectWithSuperinterfaces(CompiledClass type, Map<String, CompiledClass> interfaces) {
        if (interfaces.putIfAbsent(type.binaryName(), type) != null) return;
        for (ClassTypeSig parent : type.signature().superinterfaceSignatures())
            collectWithSuperinterfaces(classes.find(parent.classDesc(), type.binaryName()), interfaces);
    }

    /** A call selects a method by its name and erased descriptor, and callers can know any of the declarations. */
    private static SortedSet<ForwardedMethod> forwarded(List<CompiledMethod> methods) {
        SortedSet<ForwardedMethod> forwarded = new TreeSet<>(Comparator.comparing(ForwardedMethod::name)
                .thenComparing(method -> method.descriptor().descriptorString()));
        methods.forEach(method -> forwarded.add(new ForwardedMethod(method.name(), method.file().methodTypeSymbol())));
        forwarded.removeAll(IDENTITY);
        forwarded.add(TO_STRING);
        return forwarded;
    }
}
