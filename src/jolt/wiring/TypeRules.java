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
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.lang.model.SourceVersion;
import jolt.cache.Cache;
import jolt.source.ReservedPackages;

/**
 * Decides whether generated classes in a package can use a type, and writes the text that selects objects by it. A user is
 * the name of the class that needs the type.
 */
final class TypeRules {
    /** What replaces a type variable: the name of its argument, and of a wildcard that has it as its upper bound. */
    private record Argument(String name, String asUpperBound, boolean isUnbounded) {
        /** A wildcard without a bound of its own. */
        static Argument unbounded(String boundOfVariable) { return new Argument("?", upperBound(boundOfVariable), true); }
    }

    private static final Set<ClassDesc> ARRAY_INTERFACES =
            Set.of(ClassTypes.typeOf(Cloneable.class), ClassTypes.typeOf(java.io.Serializable.class));
    private static final ClassDesc CACHE = ClassTypes.typeOf(Cache.class);

    private final String generatedPackage;
    private final ClassFinder classes;

    TypeRules(String generatedPackage, ClassFinder classes) {
        this.generatedPackage = generatedPackage;
        this.classes = classes;
    }

    /** The end of the message about a type that generated code cannot use. */
    String accessible() { return "accessible from the generated classes in the package " + generatedPackage; }

    /** What {@link Class#getName} returns at run time. */
    static String binaryNameOf(ClassDesc type) {
        String descriptor = type.descriptorString();
        if (type.isPrimitive()) return type.displayName();
        return (type.isArray() ? descriptor : descriptor.substring(1, descriptor.length() - 1)).replace('/', '.');
    }

    /** Text of a type in which each class has its {@link Class#getName}. Two types have the same text only if they are equal. */
    static String nameOf(Signature type) { return nameOf(type, Map.of()); }

    /** Replaces type variables by the names of their arguments. */
    private static String nameOf(Signature type, Map<String, Argument> arguments) {
        return switch (type) {
            case BaseTypeSig base -> ClassDesc.ofDescriptor(base.signatureString()).displayName();
            case ArrayTypeSig array -> nameOf(array.componentSignature(), arguments) + "[]";
            case TypeVarSig variable -> arguments.containsKey(variable.identifier())
                    ? arguments.get(variable.identifier()).name() : variable.identifier();
            case ClassTypeSig declared -> {
                String name = declared.outerType()
                        .map(outer -> nameOf(outer, arguments) + "." + declared.className())
                        .orElseGet(() -> binaryNameOf(declared.classDesc()));
                yield declared.typeArgs().isEmpty() ? name : declared.typeArgs().stream()
                        .map(argument -> nameOf(argument, arguments))
                        .collect(Collectors.joining(", ", name + "<", ">"));
            }
        };
    }

    private static String nameOf(TypeArg argument, Map<String, Argument> arguments) {
        return switch (argument) {
            case TypeArg.Unbounded _ -> "?";
            case TypeArg.Bounded bounded -> {
                String name = nameOf(bounded.boundType(), arguments);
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
    static boolean isConcrete(Signature type) { return partsOf(type).noneMatch(TypeVarSig.class::isInstance); }

    boolean isAccessible(Signature type, String user) {
        return classesIn(type).allMatch(named -> isAccessible(named, user));
    }

    /** The classes that a type names, also in its type arguments and their bounds. */
    static Stream<ClassDesc> classesIn(Signature type) {
        return partsOf(type).filter(ClassTypeSig.class::isInstance).map(part -> ((ClassTypeSig) part).classDesc());
    }

    /** The type and every type that it names. */
    private static Stream<Signature> partsOf(Signature type) {
        return Stream.concat(Stream.of(type), switch (type) {
            case BaseTypeSig _, TypeVarSig _ -> Stream.empty();
            case ArrayTypeSig array -> partsOf(array.componentSignature());
            case ClassTypeSig declared -> Stream.concat(declared.outerType().stream().flatMap(TypeRules::partsOf),
                    declared.typeArgs().stream().flatMap(argument -> switch (argument) {
                        case TypeArg.Unbounded _ -> Stream.empty();
                        case TypeArg.Bounded bounded -> partsOf(bounded.boundType());
                    }));
        });
    }

    boolean isAccessible(ClassDesc type, String user) {
        if (type.isArray()) return isAccessible(type.componentType(), user);
        return type.isPrimitive() || isAccessible(classes.find(type, user));
    }

    /**
     * Whether a source can name the type, the modifiers allow the use, and the virtual machine does not hide the package. It does not enforce the
     * exports of application modules, which the compiler checks where a source names a type.
     */
    boolean isAccessible(CompiledClass type) {
        for (Optional<CompiledClass> current = Optional.of(type); current.isPresent(); current = current.get().enclosing()) {
            CompiledClass checked = current.get();
            if (checked.isPrivate() || !checked.isPublic() && !checked.packageName().equals(generatedPackage)) return false;
        }
        // Other languages can use names that Java does not allow.
        return SourceVersion.isName(type.qualifiedName()) && !PlatformClasses.isHidden(type);
    }

    boolean isInterface(ClassDesc type, String user) {
        return type.isClassOrInterface() && classes.find(type, user).isInterface();
    }

    /** Whether a resource can have the type: a cache, or a type of the JDK or a library that every module can use. */
    boolean canBeResource(ClassDesc type, String user) {
        if (!type.isClassOrInterface()) return false;
        if (type.equals(CACHE)) return true;
        CompiledClass found = classes.find(type, user);
        return (PlatformClasses.isJdkPackage(found.packageName()) || isInLibrary(found)) && isAccessible(found);
    }

    /** A class outside of the modules is in a library, unless its package is reserved for the JDK or Jolt. */
    private boolean isInLibrary(CompiledClass type) {
        return !classes.isInModule(type) && ReservedPackages.reservationOf(type.packageName()).isEmpty();
    }

    boolean isGeneric(ClassDesc type, String user) { return classes.find(type, user).isGeneric(); }

    boolean isSubtype(ClassDesc type, ClassDesc supertype, String user) {
        if (type.equals(supertype) || supertype.equals(ConstantDescs.CD_Object)) return true;
        if (type.isArray()) return ARRAY_INTERFACES.contains(supertype)
                || supertype.isArray() && !type.componentType().isPrimitive() && isSubtype(type.componentType(), supertype.componentType(), user);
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
        boolean clear = type.supertypes().stream().allMatch(supertype -> partsOf(supertype).allMatch(part ->
                !(part instanceof ClassTypeSig named) || named.outerType().stream().allMatch(outer -> isClear(outer, type))));
        if (!clear) return Optional.of(type);
        return type.supertypes().stream()
                .flatMap(supertype -> withUnclearSupertype(classes.find(supertype.classDesc(), type.binaryName())).stream())
                .findFirst();
    }

    /** Whether the user and the classes around it declare each type variable in the type only once. */
    private static boolean isClear(ClassTypeSig type, CompiledClass user) {
        return partsOf(type).allMatch(part ->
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
            if (parent.isInterface()) names.add(raw ? parent.binaryName() : nameOf(supertype, arguments));
            collectInterfaces(parent, raw ? Map.of() : argumentsOf(supertype, parent, arguments),
                    raw || !hasArguments(supertype) && parent.isGeneric(), names);
        }
    }

    /**
     * The arguments of a supertype and of the types around it, by the variables that they replace. Those of a type around
     * it can be wildcards. One without a bound has that of the variable that it replaces.
     */
    private static Map<String, Argument> argumentsOf(ClassTypeSig type, CompiledClass declaration,
                                                     Map<String, Argument> arguments) {
        Map<String, Argument> replaced = new HashMap<>();
        type.outerType().ifPresent(outer ->
                replaced.putAll(argumentsOf(outer, declaration.enclosing().orElseThrow(), arguments)));
        List<TypeParam> variables = declaration.signature().typeParameters();
        for (int index = 0; index < type.typeArgs().size(); index++) {
            Argument given = argumentOf(type.typeArgs().get(index), arguments);
            replaced.put(variables.get(index).identifier(), given.isUnbounded()
                    ? Argument.unbounded(boundOf(variables.get(index))) : given);
        }
        return replaced;
    }

    private static String boundOf(TypeParam variable) {
        return TypeVariables.boundsOf(variable).stream()
                .map(TypeRules::nameOf).collect(Collectors.joining(" & "));
    }

    private static Argument argumentOf(TypeArg given, Map<String, Argument> arguments) {
        if (!(given instanceof TypeArg.Bounded bounded)) return Argument.unbounded("java.lang.Object");
        if (!isWildcard(given) && bounded.boundType() instanceof TypeVarSig variable
                && arguments.containsKey(variable.identifier())) return arguments.get(variable.identifier());
        String name = nameOf(given, arguments);
        boolean hasUpperBound = bounded.wildcardIndicator() == TypeArg.Bounded.WildcardIndicator.EXTENDS;
        return new Argument(name, hasUpperBound ? name : upperBound(name), false);
    }
}
