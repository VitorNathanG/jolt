package jolt.wiring;

import java.lang.classfile.Signature;
import java.lang.classfile.Signature.ArrayTypeSig;
import java.lang.classfile.Signature.BaseTypeSig;
import java.lang.classfile.Signature.ClassTypeSig;
import java.lang.classfile.Signature.RefTypeSig;
import java.lang.classfile.Signature.TypeArg;
import java.lang.classfile.Signature.TypeParam;
import java.lang.classfile.Signature.TypeVarSig;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Decides whether the generated bootstrap of a module can use a type, and how sources and class files name it. A user is
 * the name of the class that needs the type.
 */
final class TypeRules {
    /** What replaces a type variable: the name of its argument, and of a wildcard that has it as its upper bound. */
    private record Argument(String name, String asUpperBound, boolean isUnbounded) {
        /** A wildcard without a bound of its own. */
        static Argument unbounded(String boundOfVariable) { return new Argument("?", upperBound(boundOfVariable), true); }
    }

    private final String module;
    private final ClassFinder classes;

    TypeRules(String module, ClassFinder classes) {
        this.module = module;
        this.classes = classes;
    }

    /** What {@link Class#getName} returns at run time. */
    static String binaryNameOf(ClassDesc type) {
        String descriptor = type.descriptorString();
        if (type.isPrimitive()) return type.displayName();
        return (type.isArray() ? descriptor : descriptor.substring(1, descriptor.length() - 1)).replace('/', '.');
    }

    /** Source text of a type with qualified names. Equal types have equal names. */
    String nameOf(Signature type, String user) { return nameOf(type, user, Map.of()); }

    /** Replaces type variables by the names of their arguments. */
    private String nameOf(Signature type, String user, Map<String, Argument> arguments) {
        return switch (type) {
            case BaseTypeSig base -> ClassDesc.ofDescriptor(base.signatureString()).displayName();
            case ArrayTypeSig array -> nameOf(array.componentSignature(), user, arguments) + "[]";
            case TypeVarSig variable -> arguments.containsKey(variable.identifier())
                    ? arguments.get(variable.identifier()).name() : variable.identifier();
            case ClassTypeSig declared -> {
                String name = declared.outerType()
                        .map(outer -> nameOf(outer, user, arguments) + "." + declared.className())
                        .orElseGet(() -> classes.find(declared.classDesc(), user).qualifiedName());
                yield declared.typeArgs().isEmpty() ? name : declared.typeArgs().stream()
                        .map(argument -> nameOf(argument, user, arguments))
                        .collect(Collectors.joining(", ", name + "<", ">"));
            }
        };
    }

    private String nameOf(TypeArg argument, String user, Map<String, Argument> arguments) {
        return switch (argument) {
            case TypeArg.Unbounded _ -> "?";
            case TypeArg.Bounded bounded -> {
                String name = nameOf(bounded.boundType(), user, arguments);
                yield switch (bounded.wildcardIndicator()) {
                    case NONE -> name;
                    case SUPER -> "? super " + name;
                    case EXTENDS -> bounded.boundType() instanceof TypeVarSig variable
                            && arguments.containsKey(variable.identifier())
                            ? arguments.get(variable.identifier()).asUpperBound() : upperBound(name);
                };
            }
        };
    }

    private static String upperBound(String name) {
        return name.equals("java.lang.Object") ? "?" : "? extends " + name;
    }

    /** The class that represents a type at run time. A type variable is represented by its first bound. */
    static ClassDesc erasureOf(Signature type, TypeVariables variables) {
        return switch (type) {
            case BaseTypeSig base -> ClassDesc.ofDescriptor(base.signatureString());
            case ArrayTypeSig array -> erasureOf(array.componentSignature(), variables).arrayType();
            case ClassTypeSig declared -> declared.classDesc();
            case TypeVarSig variable -> {
                TypeVariables declaring = variables.declaring(variable.identifier());
                yield erasureOf(declaring.boundsOf(variable.identifier()).getFirst(), declaring);
            }
        };
    }

    /** The type of a value that generated code converts. It must be concrete. */
    static BodyType bodyTypeOf(Signature type) {
        return new BodyType(erasureOf(type, TypeVariables.NONE),
                hasArguments(type) ? Optional.of((RefTypeSig) type) : Optional.empty());
    }

    /** Whether the type, one around it, or its component type has type arguments. */
    private static boolean hasArguments(Signature type) {
        return switch (type) {
            case ArrayTypeSig array -> hasArguments(array.componentSignature());
            case ClassTypeSig declared ->
                    !declared.typeArgs().isEmpty() || declared.outerType().map(TypeRules::hasArguments).orElse(false);
            case BaseTypeSig _, TypeVarSig _ -> false;
        };
    }

    static boolean isWildcard(TypeArg argument) {
        return !(argument instanceof TypeArg.Bounded bounded
                && bounded.wildcardIndicator() == TypeArg.Bounded.WildcardIndicator.NONE);
    }

    /** Whether the type has no type variable. */
    static boolean isConcrete(Signature type) { return consistsOf(type, part -> !(part instanceof TypeVarSig)); }

    boolean isAccessible(Signature type, String user) {
        return consistsOf(type, part -> !(part instanceof ClassTypeSig declared) || isAccessible(declared.classDesc(), user));
    }

    /** Whether the condition holds for the type and for every type that it names. */
    private static boolean consistsOf(Signature type, Predicate<Signature> condition) {
        return condition.test(type) && switch (type) {
            case BaseTypeSig _, TypeVarSig _ -> true;
            case ArrayTypeSig array -> consistsOf(array.componentSignature(), condition);
            case ClassTypeSig declared -> declared.outerType().stream().allMatch(outer -> consistsOf(outer, condition))
                    && declared.typeArgs().stream().allMatch(argument -> switch (argument) {
                        case TypeArg.Unbounded _ -> true;
                        case TypeArg.Bounded bounded -> consistsOf(bounded.boundType(), condition);
                    });
        };
    }

    boolean isAccessible(ClassDesc type, String user) {
        if (type.isArray()) return isAccessible(type.componentType(), user);
        return type.isPrimitive() || isAccessible(classes.find(type, user));
    }

    /**
     * Whether the modifiers allow the use, and the virtual machine does not hide the package. It does not enforce the
     * exports of application modules, which the compiler checks where a source names a type.
     */
    boolean isAccessible(CompiledClass type) {
        for (Optional<CompiledClass> current = Optional.of(type); current.isPresent(); current = current.get().enclosing()) {
            CompiledClass checked = current.get();
            if (checked.isPrivate() || !checked.isPublic() && !checked.packageName().equals(module)) return false;
        }
        return !PlatformClasses.isHidden(type);
    }

    boolean isInterface(ClassDesc type, String user) {
        return type.isClassOrInterface() && classes.find(type, user).isInterface();
    }

    /** Whether a resource can have the type: a class or interface of the JDK that every module can use, and not a generic one. */
    boolean canBeResource(ClassDesc type, String user) {
        if (!type.isClassOrInterface() || !PlatformClasses.isJdkPackage(type.packageName())) return false;
        CompiledClass declared = classes.find(type, user);
        return isAccessible(declared) && !declared.isGeneric();
    }

    boolean isSubtype(ClassDesc type, ClassDesc supertype, String user) {
        if (type.equals(supertype) || supertype.equals(ConstantDescs.CD_Object)) return true;
        if (!type.isClassOrInterface()) return false;
        CompiledClass declared = classes.find(type, user);
        return declared.supertypes().stream()
                .anyMatch(parent -> isSubtype(parent.classDesc(), supertype, declared.binaryName()));
    }

    /**
     * The first class among the given one and its supertypes with a supertype whose type variable is unclear. A source can
     * name an inner class without the class around it, whose variables a nested class can hide. The class file then has the
     * name of the hidden variable, as if the source had named the other one.
     */
    private Optional<CompiledClass> withUnclearSupertype(CompiledClass type) {
        boolean clear = type.supertypes().stream().allMatch(supertype -> consistsOf(supertype, part ->
                !(part instanceof ClassTypeSig named) || named.outerType().stream().allMatch(outer -> isClear(outer, type))));
        if (!clear) return Optional.of(type);
        return type.supertypes().stream()
                .flatMap(supertype -> withUnclearSupertype(classes.find(supertype.classDesc(), type.binaryName())).stream())
                .findFirst();
    }

    /** Whether the user and the classes around it declare each type variable in the type only once. */
    private static boolean isClear(ClassTypeSig type, CompiledClass user) {
        return consistsOf(type, part ->
                !(part instanceof TypeVarSig variable) || declarationsOf(variable.identifier(), user) == 1);
    }

    private static long declarationsOf(String variable, CompiledClass type) {
        long own = type.signature().typeParameters().stream().filter(found -> found.identifier().equals(variable)).count();
        return own + type.enclosing().map(outer -> declarationsOf(variable, outer)).orElse(0L);
    }

    /** Why the class file does not show which interfaces a class implements. */
    Optional<String> problemWithSupertypes(CompiledClass type) {
        return withUnclearSupertype(type).map(unclear -> "the supertypes of " + unclear.qualifiedName()
                + " name an inner class of a generic one, so its type variables must not have the names of those of the"
                + " classes around it");
    }

    /** Names of all interfaces that a class implements, directly or through its supertypes. */
    Set<String> interfacesOf(CompiledClass type) {
        Set<String> names = new TreeSet<>();
        collectInterfaces(type, Map.of(), false, names);
        return names;
    }

    /** The supertypes of a raw type have no type arguments. */
    private void collectInterfaces(CompiledClass type, Map<String, Argument> arguments, boolean raw, Set<String> names) {
        String user = type.binaryName();
        for (ClassTypeSig supertype : type.supertypes()) {
            CompiledClass parent = classes.find(supertype.classDesc(), user);
            if (parent.isInterface()) names.add(raw ? parent.qualifiedName() : nameOf(supertype, user, arguments));
            collectInterfaces(parent, raw ? Map.of() : argumentsOf(supertype, parent, user, arguments),
                    raw || !hasArguments(supertype) && parent.isGeneric(), names);
        }
    }

    /**
     * The arguments of a supertype and of the types around it, by the variables that they replace. Those of a type around
     * it can be wildcards. One without a bound has that of the variable that it replaces.
     */
    private Map<String, Argument> argumentsOf(ClassTypeSig type, CompiledClass declaration, String user,
                                              Map<String, Argument> arguments) {
        Map<String, Argument> replaced = new HashMap<>();
        type.outerType().ifPresent(outer ->
                replaced.putAll(argumentsOf(outer, declaration.enclosing().orElseThrow(), user, arguments)));
        List<TypeParam> variables = declaration.signature().typeParameters();
        for (int index = 0; index < type.typeArgs().size(); index++) {
            Argument given = argumentOf(type.typeArgs().get(index), user, arguments);
            replaced.put(variables.get(index).identifier(), given.isUnbounded()
                    ? Argument.unbounded(boundOf(variables.get(index), declaration.binaryName())) : given);
        }
        return replaced;
    }

    private String boundOf(TypeParam variable, String user) {
        return TypeVariables.boundsOf(variable).stream()
                .map(bound -> nameOf(bound, user)).collect(Collectors.joining(" & "));
    }

    private Argument argumentOf(TypeArg given, String user, Map<String, Argument> arguments) {
        if (!(given instanceof TypeArg.Bounded bounded)) return Argument.unbounded("java.lang.Object");
        if (!isWildcard(given) && bounded.boundType() instanceof TypeVarSig variable
                && arguments.containsKey(variable.identifier())) return arguments.get(variable.identifier());
        String name = nameOf(given, user, arguments);
        boolean hasUpperBound = bounded.wildcardIndicator() == TypeArg.Bounded.WildcardIndicator.EXTENDS;
        return new Argument(name, hasUpperBound ? name : upperBound(name), false);
    }
}
