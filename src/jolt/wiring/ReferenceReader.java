package jolt.wiring;

import java.lang.classfile.Attributes;
import java.lang.classfile.MethodSignature;
import java.lang.classfile.Signature;
import java.lang.classfile.Signature.ClassTypeSig;
import java.lang.classfile.Signature.TypeArg;
import java.lang.classfile.Signature.TypeParam;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.lang.model.SourceVersion;

/** Reads the interfaces that connect objects, and checks the types by which parameters of constructors select objects. */
final class ReferenceReader {
    /** A reference keeps the identity that Object gives to it. */
    private static final Set<Shape> IDENTITY = Set.of(new Shape("hashCode", List.of()), new Shape("equals", List.of(ConstantDescs.CD_Object)));
    private static final Shape TO_STRING = new Shape("toString", List.of());
    private static final Shape CLONE = new Shape("clone", List.of());

    /** What tells the methods of a class apart in a source, with erased types. */
    private record Shape(String name, List<ClassDesc> parameters) {}

    /** The erased types of a method, as a class sees them that implements the interface without type arguments. */
    private record Erased(Shape shape, ClassDesc result, List<ClassDesc> exceptions) {}

    /** A method, with its types as members of the requested interface and as it declares them. */
    private record Declared(CompiledMethod method, Erased seen, Erased own) {
        CompiledClass owner() { return method.owner(); }
    }

    /** An interface with the erased arguments of its type parameters. Those that are missing have the erasure of their bounds. */
    private record Visited(CompiledClass type, Map<String, ClassDesc> arguments) {}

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
        SequencedMap<String, Visited> interfaces = new LinkedHashMap<>();
        CompiledClass own = classes.find(type.classDesc(), user);
        collectWithSuperinterfaces(new Visited(own, Map.of()), own.isGeneric(), interfaces);
        SequencedMap<Shape, List<Declared>> declared = new TreeMap<>(Comparator.comparing(Shape::name)
                .thenComparing(shape -> shape.parameters().toString()));
        for (Visited visited : interfaces.values())
            for (CompiledMethod method : visited.type().methods())
                if (!method.isStatic() && !method.isPrivate()) {
                    Declared found = new Declared(method, erased(method, visited), erased(method, new Visited(visited.type(), Map.of())));
                    declared.computeIfAbsent(found.seen().shape(), _ -> new ArrayList<>()).add(found);
                }
        if (declared.containsKey(new Shape("finalize", List.of())))
            return rejected(parameter, "an interface that declares finalize() cannot be injected");
        IDENTITY.forEach(declared::remove);
        List<ForwardedMethod> methods = new ArrayList<>();
        for (Map.Entry<Shape, List<Declared>> group : declared.entrySet()) {
            try {
                Optional<String> reason = reasonAgainst(group.getKey(), group.getValue());
                if (reason.isPresent()) return rejected(parameter, reason.get() + " or use @Direct");
                methods.add(forwarded(own, group.getKey(), group.getValue()));
            } catch (ClassFinder.MissingClassException e) {
                return rejected(parameter, e.getMessage() + "; add its library or use @Direct");
            }
        }
        if (!declared.containsKey(TO_STRING)) methods.add(new ForwardedMethod(TO_STRING.name(), List.of(), List.of(),
                Signature.of(ConstantDescs.CD_String), List.of(), own.type(), List.of(), false));
        Stream<String> names = Stream.concat(interfaces.values().stream().flatMap(visited -> visited.type().memberTypes().stream()),
                methods.stream().flatMap(method -> method.variables().stream()).map(TypeParam::identifier));
        return new ReferenceModel(TypeRules.nameOf(type), type.classDesc(), type, methods, names.collect(Collectors.toSet()));
    }

    /** Why no source can implement the declarations with one method, up to what a user can do instead of using the object directly. */
    private Optional<String> reasonAgainst(Shape shape, List<Declared> declarations) {
        String start = "the method " + shape.name() + " of an injected interface ";
        if (!SourceVersion.isName(shape.name())) return Optional.of(start + "has a name that Java does not allow; rename it");
        for (Declared found : declarations) {
            String user = found.owner().binaryName();
            Optional<ClassDesc> hidden = typesOf(found.seen()).filter(named -> !rules.isAccessible(named, user)).findFirst();
            if (hidden.isPresent()) return Optional.of(start + "uses " + classes.find(elementOf(hidden.get()), user).qualifiedName()
                    + ", which must be accessible from the generated module bootstrap; make it accessible");
            if (shape.equals(CLONE) && found.seen().exceptions().stream().anyMatch(exception -> !canCloneThrow(exception, user)))
                return Optional.of(start + "declares a checked exception other than CloneNotSupportedException; change it");
            // A call with erased types fits only the first bound. The type arguments of a generic interface are not used, so its calls need none.
            if (!found.owner().isGeneric() && found.method().signature().typeParameters().stream().map(TypeVariables::boundsOf)
                    .filter(bounds -> bounds.size() > 1).flatMap(List::stream).anyMatch(bound -> !rules.isAccessible(bound, user)))
                return Optional.of(start + "has a type variable whose bounds must be accessible from the generated module bootstrap; make them accessible");
        }
        if (mostSpecific(declarations).isEmpty()) return Optional.of(start + "has no declaration whose result fits all others; declare it in the interface");
        for (Declared first : declarations)
            for (Declared second : declarations)
                if (areDistinct(first, second)) return Optional.of(start
                        + "has two declarations that its type arguments make equal in class files; rename one");
        return Optional.empty();
    }

    /**
     * Whether an implementation can have another method for each, although the requested interface has type arguments with which both have
     * the same erased parameters. Not if one overrides the other already where it is declared.
     */
    private boolean areDistinct(Declared lower, Declared upper) {
        if (lower == upper || lower.own().shape().equals(upper.own().shape())) return false;
        SequencedMap<String, Visited> above = new LinkedHashMap<>();
        collectWithSuperinterfaces(new Visited(lower.owner(), Map.of()), false, above);
        Visited seen = above.get(upper.owner().binaryName());
        return seen != null && !erased(upper.method(), seen).shape().equals(lower.own().shape());
    }

    /** A class cannot declare more exceptions for this method than Object. */
    private boolean canCloneThrow(ClassDesc exception, String user) {
        return Stream.of(CloneNotSupportedException.class, RuntimeException.class, Error.class)
                .anyMatch(allowed -> rules.isSubtype(exception, ClassTypes.typeOf(allowed), user));
    }

    private static Stream<ClassDesc> typesOf(Erased method) {
        return Stream.of(method.shape().parameters().stream(), Stream.of(method.result()), method.exceptions().stream()).flatMap(part -> part);
    }

    private static ClassDesc elementOf(ClassDesc type) { return type.isArray() ? elementOf(type.componentType()) : type; }

    /**
     * Joins the declarations that one method implements. It has the most specific result, and only exceptions that all of them allow. It
     * calls one that declares no others, or else the method as a member of the requested interface.
     */
    private ForwardedMethod forwarded(CompiledClass requested, Shape shape, List<Declared> declarations) {
        String user = requested.binaryName();
        Declared specific = mostSpecific(declarations).orElseThrow();
        List<ClassDesc> exceptions = exceptionsOf(declarations, user);
        if (canRepeat(specific, declarations)) return repeated(specific, requested, declarations, exceptions);

        ClassDesc result = specific.seen().result();
        Optional<Declared> called = declarations.stream().filter(found -> rules.isAccessible(found.owner())
                && typesOf(found.own()).allMatch(type -> rules.isAccessible(type, user))
                && found.own().exceptions().stream().allMatch(type -> isAllowed(type, exceptions, user))).findFirst();
        List<ClassDesc> parameters = called.map(found -> found.own().shape().parameters()).orElse(shape.parameters());
        List<Optional<ClassDesc>> casts = new ArrayList<>();
        for (int index = 0; index < parameters.size(); index++)
            casts.add(Optional.of(parameters.get(index)).filter(Predicate.not(shape.parameters().get(index)::equals)));
        return new ForwardedMethod(shape.name(), List.of(), signaturesOf(shape.parameters()), Signature.of(result),
                signaturesOf(exceptions), called.map(Declared::owner).orElse(requested).type(), casts,
                called.isPresent() && !called.get().own().result().equals(result));
    }

    /** The first declaration whose erased result fits all others. */
    private Optional<Declared> mostSpecific(List<Declared> declarations) {
        return declarations.stream().filter(found -> declarations.stream().allMatch(other ->
                rules.isSubtype(found.seen().result(), other.seen().result(), found.owner().binaryName()))).findFirst();
    }

    private List<ClassDesc> exceptionsOf(List<Declared> declarations, String user) {
        return declarations.stream().flatMap(found -> found.seen().exceptions().stream()).distinct()
                .filter(type -> declarations.stream().allMatch(other -> isAllowed(type, other.seen().exceptions(), user))).toList();
    }

    /**
     * Whether the generated method can have the types of the declaration with their arguments and variables. The compiler then infers
     * nothing, and selects this method among overloads. A generic interface is implemented without type arguments, so its methods need erased types.
     */
    private boolean canRepeat(Declared specific, List<Declared> declarations) {
        MethodSignature signature = specific.method().signature();
        if (declarations.stream().anyMatch(found -> found.owner().isGeneric()
                || !found.method().signature().typeParameters().equals(signature.typeParameters())
                || !found.method().signature().arguments().equals(signature.arguments())
                // With an equal erasure, the first of two results need not be the more specific one.
                || found.seen().result().equals(specific.seen().result()) && !found.method().signature().result().equals(signature.result())))
            return false;
        String user = specific.owner().binaryName();
        try {
            return Stream.of(signature.arguments().stream(), Stream.of(signature.result()), signature.throwableSignatures().stream(),
                            signature.typeParameters().stream().flatMap(variable -> TypeVariables.boundsOf(variable).stream()))
                    .flatMap(part -> part).allMatch(type -> rules.isAccessible(type, user));
        } catch (ClassFinder.MissingClassException e) {
            // Only a type argument or a further bound is missing, which erased types do not need.
            return false;
        }
    }

    /** If the declarations have different exceptions, the requested interface has only those that all of them allow. */
    private ForwardedMethod repeated(Declared found, CompiledClass requested, List<Declared> declarations, List<ClassDesc> common) {
        MethodSignature signature = found.method().signature();
        Set<ClassDesc> own = Set.copyOf(found.seen().exceptions());
        boolean equal = declarations.stream().allMatch(other -> own.equals(Set.copyOf(other.seen().exceptions())));
        List<Signature> exceptions = equal && !signature.throwableSignatures().isEmpty() ? List.copyOf(signature.throwableSignatures())
                : signaturesOf(equal ? found.own().exceptions() : common);
        CompiledClass called = equal && rules.isAccessible(found.owner()) ? found.owner() : requested;
        return new ForwardedMethod(found.method().name(), signature.typeParameters(), signature.arguments(), signature.result(),
                exceptions, called.type(), signature.arguments().stream().map(_ -> Optional.<ClassDesc>empty()).toList(), false);
    }

    private static List<Signature> signaturesOf(List<ClassDesc> types) { return types.stream().map(Signature::of).toList(); }

    private boolean isAllowed(ClassDesc exception, List<ClassDesc> declared, String user) {
        return Stream.concat(declared.stream(), Stream.of(ClassTypes.typeOf(RuntimeException.class), ClassTypes.typeOf(Error.class)))
                .anyMatch(type -> rules.isSubtype(exception, type, user));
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

    /** The superinterfaces of an interface without its type arguments have none either. */
    private void collectWithSuperinterfaces(Visited visited, boolean raw, Map<String, Visited> interfaces) {
        CompiledClass type = visited.type();
        if (interfaces.putIfAbsent(type.binaryName(), visited) != null) return;
        for (ClassTypeSig parent : type.signature().superinterfaceSignatures()) {
            CompiledClass found = classes.find(parent.classDesc(), type.binaryName());
            Map<String, ClassDesc> arguments = new HashMap<>();
            if (!raw)
                for (int index = 0; index < parent.typeArgs().size(); index++)
                    arguments.put(found.signature().typeParameters().get(index).identifier(),
                            erasureOf(((TypeArg.Bounded) parent.typeArgs().get(index)).boundType(), List.of(), visited));
            collectWithSuperinterfaces(new Visited(found, arguments), arguments.isEmpty() && found.isGeneric(), interfaces);
        }
    }

    private static Erased erased(CompiledMethod method, Visited visited) {
        MethodSignature signature = method.signature();
        List<TypeParam> variables = signature.typeParameters();
        List<ClassDesc> exceptions = signature.throwableSignatures().isEmpty()
                ? method.file().findAttribute(Attributes.exceptions()).stream().flatMap(declared -> declared.exceptions().stream())
                        .map(type -> type.asSymbol()).toList()
                : signature.throwableSignatures().stream().map(type -> erasureOf(type, variables, visited)).toList();
        return new Erased(new Shape(method.name(), signature.arguments().stream().map(type -> erasureOf(type, variables, visited)).toList()),
                erasureOf(signature.result(), variables, visited), exceptions);
    }

    /** The variables of a method hide those of its interface. */
    private static ClassDesc erasureOf(Signature type, List<TypeParam> variables, Visited visited) {
        return switch (type) {
            case Signature.BaseTypeSig base -> ClassDesc.ofDescriptor(base.signatureString());
            case Signature.ArrayTypeSig array -> erasureOf(array.componentSignature(), variables, visited).arrayType();
            case ClassTypeSig declared -> declared.classDesc();
            case Signature.TypeVarSig variable -> {
                Optional<TypeParam> own = find(variables, variable.identifier());
                if (own.isEmpty() && visited.arguments().containsKey(variable.identifier())) yield visited.arguments().get(variable.identifier());
                TypeParam declared = own.or(() -> find(visited.type().signature().typeParameters(), variable.identifier())).orElseThrow();
                yield erasureOf(TypeVariables.boundsOf(declared).getFirst(), own.isPresent() ? variables : List.of(), visited);
            }
        };
    }

    private static Optional<TypeParam> find(List<TypeParam> variables, String name) {
        return variables.stream().filter(variable -> variable.identifier().equals(name)).findFirst();
    }
}
