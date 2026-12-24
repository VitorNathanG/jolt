package jolt.processor;

import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.Parameterizable;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.TypeParameterElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.ElementFilter;
import javax.lang.model.util.Types;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.stream.Stream;

/** Reads the interfaces that connect objects: those that a bean implements and those that its constructor asks for. */
final class ReferenceReader {
    private static final ForwardedMethod TO_STRING =
            new ForwardedMethod("toString", MethodTypeDesc.of(ConstantDescs.CD_String));
    /** A reference keeps the identity that Object gives to it. */
    private static final Set<ForwardedMethod> IDENTITY = Set.of(
            new ForwardedMethod("hashCode", MethodTypeDesc.of(ConstantDescs.CD_int)),
            new ForwardedMethod("equals", MethodTypeDesc.of(ConstantDescs.CD_boolean, ConstantDescs.CD_Object)));

    private final Types types;
    private final TypeRules rules;
    private final ProcessorDiagnostics diagnostics;

    ReferenceReader(Types types, TypeRules rules, ProcessorDiagnostics diagnostics) {
        this.types = types;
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
        Set<TypeElement> interfaces = new LinkedHashSet<>();
        collectWithSuperinterfaces((TypeElement) type.asElement(), interfaces);
        if (!interfaces.stream().flatMap(ReferenceReader::typesIn).allMatch(rules::isResolved)) {
            diagnostics.errorReportedByCompiler();
            return null;
        }
        List<ExecutableElement> declared = interfaces.stream().flatMap(ReferenceReader::methodsOf).toList();
        if (declared.stream().anyMatch(method ->
                method.getSimpleName().contentEquals("finalize") && method.getParameters().isEmpty()))
            return rejected(parameter, "an interface that declares finalize() cannot be injected");
        return new ReferenceModel(rules.nameOf(type), rules.classOf(type), rules.classSignatureOf(type),
                List.copyOf(forwarded(declared)));
    }

    /** Whether an object can be selected for the interface. Reports at the parameter why not. */
    boolean canBeDirect(VariableElement parameter) {
        String problem = problemWith(parameter.asType());
        if (problem != null) diagnostics.error(parameter, problem);
        return problem == null;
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

    /** The declared methods that a caller can use on an object of the interface. */
    private static Stream<ExecutableElement> methodsOf(TypeElement type) {
        return ElementFilter.methodsIn(type.getEnclosedElements()).stream()
                .filter(method -> !method.getModifiers().contains(Modifier.STATIC)
                        && !method.getModifiers().contains(Modifier.PRIVATE));
    }

    private void collectWithSuperinterfaces(TypeElement type, Set<TypeElement> interfaces) {
        if (!interfaces.add(type)) return;
        for (TypeMirror parent : type.getInterfaces())
            collectWithSuperinterfaces((TypeElement) ((DeclaredType) parent).asElement(), interfaces);
    }

    /** The types in the header of an interface and in the declarations of its methods. */
    private static Stream<TypeMirror> typesIn(TypeElement type) {
        return Stream.of(type.getInterfaces().stream(), boundsOf(type),
                methodsOf(type).flatMap(ReferenceReader::typesIn)).flatMap(part -> part);
    }

    private static Stream<TypeMirror> typesIn(ExecutableElement method) {
        return Stream.of(
                        Stream.of(method.getReturnType()),
                        method.getParameters().stream().map(VariableElement::asType),
                        method.getThrownTypes().stream(),
                        boundsOf(method))
                .flatMap(part -> part);
    }

    private static Stream<TypeMirror> boundsOf(Parameterizable declaration) {
        return declaration.getTypeParameters().stream().map(TypeParameterElement::getBounds).flatMap(Collection::stream);
    }

    /** A call selects a method by its name and erased descriptor, and callers can know any of the declarations. */
    private SortedSet<ForwardedMethod> forwarded(List<ExecutableElement> methods) {
        SortedSet<ForwardedMethod> forwarded = new TreeSet<>(Comparator.comparing(ForwardedMethod::name)
                .thenComparing(method -> method.descriptor().descriptorString()));
        for (ExecutableElement method : methods)
            forwarded.add(new ForwardedMethod(method.getSimpleName().toString(), MethodTypeDesc.of(
                    rules.classOf(method.getReturnType()),
                    method.getParameters().stream().map(parameter -> rules.classOf(parameter.asType())).toList())));
        forwarded.removeAll(IDENTITY);
        forwarded.add(TO_STRING);
        return forwarded;
    }
}
