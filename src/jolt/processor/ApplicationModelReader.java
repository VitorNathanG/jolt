package jolt.processor;

import jolt.api.Direct;
import jolt.model.Dependency;

import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Types;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Reads and validates the objects of a module: their classes, interfaces and constructor dependencies. */
final class ApplicationModelReader {
    private final Types types;
    private final ProcessorDiagnostics diagnostics;
    private final TypeRules rules;
    private final ReferenceReader references;
    private final PositionReader positions;

    ApplicationModelReader(Types types, TypeRules rules, ReferenceReader references, PositionReader positions,
                           ProcessorDiagnostics diagnostics) {
        this.types = types;
        this.rules = rules;
        this.references = references;
        this.positions = positions;
        this.diagnostics = diagnostics;
    }

    /** Models by class name, first of all services and then of all controllers. */
    Map<String, BeanModel> read(Set<? extends Element> services, Set<? extends Element> controllers) {
        Map<String, BeanModel> beans = new LinkedHashMap<>();
        collect(services, beans);
        collect(controllers, beans);
        return Collections.unmodifiableMap(beans);
    }

    private void collect(Set<? extends Element> elements, Map<String, BeanModel> beans) {
        for (Element element : elements.stream().sorted(Comparator.comparing(Object::toString)).toList()) {
            TypeElement type = concretePublicClass(element);
            if (type == null) continue;
            String typeName = type.getQualifiedName().toString();
            if (beans.containsKey(typeName)) {
                diagnostics.error(type, "a class cannot be both @Service and @Controller");
                continue;
            }
            List<DependencyModel> dependencies = constructorDependencies(type);
            if (dependencies == null) continue;
            beans.put(typeName, new BeanModel(type, typeName, rules.binaryNameOf(types.erasure(type.asType())),
                    List.copyOf(references.interfacesOf(type)), dependencies));
        }
    }

    private TypeElement concretePublicClass(Element element) {
        if (!(element instanceof TypeElement type) || element.getKind() != ElementKind.CLASS) {
            diagnostics.error(element, "Jolt beans must be concrete classes");
            return null;
        }
        if (type.getModifiers().contains(Modifier.ABSTRACT)
                || !type.getModifiers().contains(Modifier.PUBLIC)) {
            diagnostics.error(type, "Jolt beans must be public, concrete classes");
            return null;
        }
        return type;
    }

    private List<DependencyModel> constructorDependencies(TypeElement type) {
        List<ExecutableElement> constructors = type.getEnclosedElements().stream()
                .filter(element -> element.getKind() == ElementKind.CONSTRUCTOR)
                .map(ExecutableElement.class::cast)
                .toList();
        if (constructors.isEmpty()) return List.of();
        if (constructors.size() != 1) {
            diagnostics.error(type, "Jolt beans must declare exactly one constructor");
            return null;
        }
        ExecutableElement constructor = constructors.getFirst();
        if (!constructor.getModifiers().contains(Modifier.PUBLIC)) {
            diagnostics.error(constructor, "the Jolt bean constructor must be public");
            return null;
        }
        List<DependencyModel> dependencies = new ArrayList<>();
        for (VariableElement parameter : constructor.getParameters()) {
            DependencyModel dependency = dependencyOf(parameter);
            if (dependency == null) return null;
            dependencies.add(dependency);
        }
        return dependencies;
    }

    private DependencyModel dependencyOf(VariableElement parameter) {
        TypeMirror type = types.erasure(parameter.asType());
        if (!rules.isResolved(parameter.asType()) || !rules.isResolved(type)) {
            diagnostics.errorReportedByCompiler();
            return null;
        }
        if (parameter.getAnnotation(Direct.class) != null) return directDependencyOf(parameter, type);
        if (!references.isInterface(type)) {
            if (rules.isAccessible(type)) return new DependencyModel.OnClass(rules.nameOf(type),
                    dependency(Dependency.Kind.CLASS, rules.binaryNameOf(type), parameter));
            diagnostics.error(parameter, "an injected class must be accessible from the generated module bootstrap");
            return null;
        }
        TypeMirror element = listElement(parameter.asType());
        if (element == null) {
            ReferenceModel reference = references.read(parameter, parameter.asType());
            return reference == null ? null : new DependencyModel.OnInterface(reference,
                    dependency(Dependency.Kind.INTERFACE, reference.type(), parameter));
        }
        if (!references.isInterface(types.erasure(element))) {
            diagnostics.error(parameter, "the element type of an injected list must be an interface");
            return null;
        }
        ReferenceModel reference = references.read(parameter, element);
        return reference == null ? null : new DependencyModel.OnAll(reference,
                dependency(Dependency.Kind.ALL, reference.type(), parameter));
    }

    private Dependency dependency(Dependency.Kind kind, String type, VariableElement parameter) {
        return new Dependency(kind, type, positions.ofType(parameter));
    }

    private DependencyModel directDependencyOf(VariableElement parameter, TypeMirror erasure) {
        if (!references.isInterface(erasure)) {
            diagnostics.error(parameter, "@Direct needs an interface; the object of a class is always passed itself");
            return null;
        }
        if (isList(parameter.asType())) {
            diagnostics.error(parameter, "@Direct cannot be used on a list");
            return null;
        }
        String type = references.readDirect(parameter);
        return type == null ? null
                : new DependencyModel.OnDirect(dependency(Dependency.Kind.DIRECT, type, parameter));
    }

    private static boolean isList(TypeMirror type) {
        return type instanceof DeclaredType declared
                && ((TypeElement) declared.asElement()).getQualifiedName().contentEquals(List.class.getName());
    }

    /** The element type if the type is a List with one that is not a wildcard, or null. */
    private TypeMirror listElement(TypeMirror type) {
        if (!isList(type) || ((DeclaredType) type).getTypeArguments().isEmpty()) return null;
        TypeMirror element = ((DeclaredType) type).getTypeArguments().getFirst();
        return element.getKind() == TypeKind.WILDCARD ? null : element;
    }
}
