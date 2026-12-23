package jolt.processor;

import javax.lang.model.element.Element;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.ExecutableType;
import javax.lang.model.type.IntersectionType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.type.TypeVariable;
import javax.lang.model.util.ElementFilter;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Reads the interfaces that connect objects: those that a bean implements and those that its constructor asks for. */
final class ReferenceReader {
    private final Types types;
    private final Elements elements;
    private final TypeRules rules;
    private final ProcessorDiagnostics diagnostics;

    ReferenceReader(Types types, Elements elements, TypeRules rules, ProcessorDiagnostics diagnostics) {
        this.types = types;
        this.elements = elements;
        this.rules = rules;
        this.diagnostics = diagnostics;
    }

    /** Names of all interfaces that a class implements, directly or through its supertypes. */
    Set<String> interfacesOf(TypeElement type) {
        Set<String> names = new TreeSet<>();
        collectInterfaces(type.asType(), names);
        return names;
    }

    private void collectInterfaces(TypeMirror type, Set<String> names) {
        for (TypeMirror supertype : types.directSupertypes(type)) {
            if (isInterface(supertype)) names.add(rules.nameOf(supertype));
            collectInterfaces(supertype, names);
        }
    }

    boolean isInterface(TypeMirror type) {
        return type.getKind() == TypeKind.DECLARED && ((DeclaredType) type).asElement().getKind().isInterface();
    }

    /** Returns null after reporting at the parameter why no reference to the interface can be generated. */
    ReferenceModel read(VariableElement parameter, TypeMirror requested) {
        String problem = isSealed(requested) ? "a sealed interface cannot be injected" : problemWith(requested);
        if (problem != null) return rejected(parameter, problem);

        DeclaredType type = (DeclaredType) requested;
        List<List<ExecutableElement>> declared = equivalentMethods(type);
        if (!declared.stream().flatMap(List::stream).allMatch(method -> isResolved(memberOf(type, method)))) {
            diagnostics.errorReportedByCompiler();
            return null;
        }
        List<ForwardingMethod> methods = new ArrayList<>();
        Set<String> erasures = new HashSet<>();
        for (List<ExecutableElement> equivalent : declared) {
            ExecutableElement first = equivalent.getFirst();
            if (first.getSimpleName().contentEquals("finalize") && first.getParameters().isEmpty())
                return rejected(parameter, "an interface that declares finalize() cannot be injected");
            if (haveConflictingErasures(equivalent, type, erasures))
                return rejected(parameter, "the type arguments make overloads of " + first.getSimpleName() + " conflict");
            Optional<ExecutableElement> chosen = mostSpecific(equivalent, type);
            if (chosen.isEmpty())
                return rejected(parameter, "the declarations of " + first.getSimpleName() + " cannot be implemented together");
            ExecutableType signature = memberOf(type, chosen.get());
            if (signature.getTypeVariables().stream().flatMap(variable -> boundsOf(variable).stream())
                    .anyMatch(bound -> bound.getKind() == TypeKind.ARRAY))
                return rejected(parameter, "the type arguments make an array the bound of a type variable of "
                        + first.getSimpleName());
            List<TypeMirror> exceptions = commonExceptions(signature, equivalent, type);
            if (first.getSimpleName().contentEquals("clone") && first.getParameters().isEmpty()
                    && exceptions.stream().anyMatch(ReferenceReader::isForbiddenInClone))
                return rejected(parameter, "clone() of an injected interface can only throw CloneNotSupportedException");
            if (!isAccessible(signature, exceptions))
                return rejected(parameter, "the types of " + first.getSimpleName()
                        + " must be accessible from the generated module bootstrap");
            methods.add(forwardingMethod(first.getSimpleName().toString(), signature, exceptions));
        }
        return new ReferenceModel(rules.nameOf(type), methods);
    }

    /** Returns the name of the interface, or null after reporting at the parameter why no object can be selected for it. */
    String readDirect(VariableElement parameter) {
        String problem = problemWith(parameter.asType());
        if (problem == null) return rules.nameOf(parameter.asType());
        diagnostics.error(parameter, problem);
        return null;
    }

    private static boolean isSealed(TypeMirror type) {
        return type instanceof DeclaredType declared && declared.asElement().getModifiers().contains(Modifier.SEALED);
    }

    private ReferenceModel rejected(VariableElement parameter, String problem) {
        diagnostics.error(parameter, problem);
        return null;
    }

    private String problemWith(TypeMirror type) {
        if (!(type instanceof DeclaredType declared)) return "an injected interface must not be a type variable";
        TypeElement element = (TypeElement) declared.asElement();
        if (declared.getTypeArguments().isEmpty() && !element.getTypeParameters().isEmpty())
            return "an injected generic interface needs type arguments";
        if (declared.getTypeArguments().stream().anyMatch(argument -> argument.getKind() == TypeKind.WILDCARD))
            return "a type argument of an injected interface must not be a wildcard";
        if (!rules.isConcrete(type)) return "an injected interface must not contain unresolved type variables";
        if (!rules.isAccessible(type))
            return "an injected interface must be accessible from the generated module bootstrap";
        return null;
    }

    /** Groups the methods to forward, so that one implementation covers each group. */
    private List<List<ExecutableElement>> equivalentMethods(DeclaredType type) {
        List<List<ExecutableElement>> groups = new ArrayList<>();
        for (ExecutableElement method : ElementFilter.methodsIn(elements.getAllMembers((TypeElement) type.asElement()))) {
            if (!isForwarded(method)) continue;
            groups.stream().filter(group -> group.stream().anyMatch(other -> areEquivalent(method, other, type)))
                    .findFirst()
                    .orElseGet(() -> {
                        List<ExecutableElement> group = new ArrayList<>();
                        groups.add(group);
                        return group;
                    })
                    .add(method);
        }
        return groups;
    }

    /** The generated class has its own toString, and keeps the identity that Object gives to it. */
    private static boolean isForwarded(ExecutableElement method) {
        Element owner = method.getEnclosingElement();
        if (!owner.getKind().isInterface()) return false;
        if (method.getModifiers().contains(Modifier.STATIC) || method.getModifiers().contains(Modifier.PRIVATE))
            return false;
        String name = method.getSimpleName().toString();
        return switch (method.getParameters().size()) {
            case 0 -> !name.equals("toString") && !name.equals("hashCode");
            case 1 -> !name.equals("equals") || !hasName(method.getParameters().getFirst().asType(), "java.lang.Object");
            default -> true;
        };
    }

    private static boolean hasName(TypeMirror type, String name) {
        return type.getKind() == TypeKind.DECLARED
                && ((TypeElement) ((DeclaredType) type).asElement()).getQualifiedName().contentEquals(name);
    }

    private boolean areEquivalent(ExecutableElement method, ExecutableElement other, DeclaredType type) {
        if (!method.getSimpleName().equals(other.getSimpleName())) return false;
        ExecutableType signature = memberOf(type, method);
        ExecutableType otherSignature = memberOf(type, other);
        return types.isSubsignature(signature, otherSignature) || types.isSubsignature(otherSignature, signature);
    }

    /**
     * A class cannot implement two methods with the same erasure unless one overrides the other, and a call is ambiguous
     * between declarations that only the type arguments make equivalent.
     */
    private boolean haveConflictingErasures(List<ExecutableElement> equivalent, DeclaredType type, Set<String> used) {
        Set<String> erasures = new HashSet<>();
        for (ExecutableElement method : equivalent) erasures.add(erasureOf(method, (ExecutableType) method.asType()));
        if (erasures.size() > 1) return true;
        erasures.add(erasureOf(equivalent.getFirst(), memberOf(type, equivalent.getFirst())));
        return erasures.stream().filter(erasure -> !used.add(erasure)).count() > 0;
    }

    /** The clone method of every class overrides the one of Object. */
    private static boolean isForbiddenInClone(TypeMirror exception) {
        return !hasName(exception, "java.lang.CloneNotSupportedException");
    }

    /** The declaration whose signature and result satisfy all others. */
    private Optional<ExecutableElement> mostSpecific(List<ExecutableElement> methods, DeclaredType type) {
        return methods.stream()
                .filter(method -> methods.stream().allMatch(other -> method == other
                        || canReplace(memberOf(type, method), memberOf(type, other))))
                .findFirst();
    }

    private boolean canReplace(ExecutableType method, ExecutableType other) {
        if (!types.isSubsignature(method, other)) return false;
        TypeMirror result = method.getReturnType();
        TypeMirror otherResult = other.getReturnType();
        // A signature that equals only the erasure of the other one can also have the erased result.
        return isSubtype(result, otherResult)
                || !types.isSubsignature(other, method) && isErasedSubtype(result, otherResult);
    }

    /**
     * Compares the erasures where neither type is a subtype of the other. The type variables of two generic methods
     * always differ, and a raw type can replace a parameterized one. Java rejects any other such interface.
     */
    private boolean isSubtype(TypeMirror type, TypeMirror other) {
        if (type.getKind() == TypeKind.VOID || other.getKind() == TypeKind.VOID) return type.getKind() == other.getKind();
        return types.isSubtype(type, other) || !types.isSubtype(other, type) && isErasedSubtype(type, other);
    }

    private boolean isErasedSubtype(TypeMirror type, TypeMirror other) {
        return types.isSubtype(types.erasure(type), types.erasure(other));
    }

    /** The exceptions that every declaration allows. */
    private List<TypeMirror> commonExceptions(ExecutableType chosen, List<ExecutableElement> methods, DeclaredType type) {
        List<ExecutableType> signatures = methods.stream().map(method -> memberOf(type, method)).toList();
        Stream<? extends TypeMirror> ofOthers = signatures.stream()
                .flatMap(signature -> signature.getThrownTypes().stream())
                .filter(exception -> exception.getKind() != TypeKind.TYPEVAR);
        List<TypeMirror> common = new ArrayList<>();
        Set<String> names = new HashSet<>();
        Stream.concat(chosen.getThrownTypes().stream(), ofOthers)
                .filter(exception -> signatures.stream().allMatch(signature -> signature.getThrownTypes().stream()
                        .anyMatch(allowed -> isSubtype(exception, allowed))))
                .forEach(exception -> { if (names.add(rules.nameOf(exception))) common.add(exception); });
        return common;
    }

    private boolean isResolved(ExecutableType signature) {
        return typesIn(signature, signature.getThrownTypes()).allMatch(rules::isResolved);
    }

    private boolean isAccessible(ExecutableType signature, List<TypeMirror> exceptions) {
        return typesIn(signature, exceptions).allMatch(rules::isAccessible);
    }

    private static Stream<TypeMirror> typesIn(ExecutableType signature, List<? extends TypeMirror> exceptions) {
        return Stream.of(
                        Stream.of(signature.getReturnType()),
                        signature.getParameterTypes().stream(),
                        exceptions.stream(),
                        signature.getTypeVariables().stream().flatMap(variable -> boundsOf(variable).stream()))
                .flatMap(part -> part);
    }

    private ForwardingMethod forwardingMethod(String name, ExecutableType signature, List<TypeMirror> exceptions) {
        return new ForwardingMethod(name,
                signature.getTypeVariables().stream().map(this::declarationOf).toList(),
                rules.nameOf(signature.getReturnType()),
                signature.getParameterTypes().stream().map(rules::nameOf).toList(),
                exceptions.stream().map(rules::nameOf).toList());
    }

    private TypeParameter declarationOf(TypeVariable variable) {
        return new TypeParameter(rules.nameOf(variable), boundsOf(variable).stream().map(rules::nameOf).toList());
    }

    private static List<? extends TypeMirror> boundsOf(TypeVariable variable) {
        TypeMirror bound = variable.getUpperBound();
        return bound instanceof IntersectionType intersection ? intersection.getBounds() : List.of(bound);
    }

    private String erasureOf(ExecutableElement method, ExecutableType signature) {
        return signature.getParameterTypes().stream()
                .map(parameter -> rules.nameOf(types.erasure(parameter)))
                .collect(Collectors.joining(", ", method.getSimpleName() + "(", ")"));
    }

    private ExecutableType memberOf(DeclaredType type, ExecutableElement method) {
        return (ExecutableType) types.asMemberOf(type, method);
    }
}
