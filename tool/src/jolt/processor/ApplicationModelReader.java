package jolt.processor;

import jolt.api.Controller;
import jolt.api.Get;
import jolt.api.HttpRequest;
import jolt.api.HttpResponse;
import jolt.api.Service;

import javax.annotation.processing.RoundEnvironment;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Reads and validates the Jolt application model from one processing round. */
final class ApplicationModelReader {
    private final Types types;
    private final TypeMirror requestType;
    private final TypeMirror responseType;
    private final ProcessorDiagnostics diagnostics;

    ApplicationModelReader(Types types, Elements elements, ProcessorDiagnostics diagnostics) {
        this.types = types;
        this.requestType = elements.getTypeElement(HttpRequest.class.getName()).asType();
        this.responseType = elements.getTypeElement(HttpResponse.class.getName()).asType();
        this.diagnostics = diagnostics;
    }

    Map<String, BeanModel> read(RoundEnvironment round) {
        Map<String, BeanModel> beans = new LinkedHashMap<>();
        collect(round.getElementsAnnotatedWith(Service.class), false, beans);
        collect(round.getElementsAnnotatedWith(Controller.class), true, beans);
        validateRouteOwnership(round);
        validateUniqueRoutes(beans.values());
        return Collections.unmodifiableMap(new LinkedHashMap<>(beans));
    }

    private void collect(Set<? extends Element> elements, boolean controller,
                         Map<String, BeanModel> beans) {
        for (Element element : elements.stream().sorted(Comparator.comparing(Object::toString)).toList()) {
            TypeElement type = concretePublicClass(element);
            if (type == null) continue;
            String typeName = type.getQualifiedName().toString();
            if (beans.containsKey(typeName)) {
                diagnostics.error(type, "a class cannot be both @Service and @Controller");
                continue;
            }
            List<String> dependencies = constructorDependencies(type);
            if (dependencies == null) continue;
            beans.put(typeName, new BeanModel(type, typeName, dependencies,
                    controller ? routesOf(type) : List.of()));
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

    private List<String> constructorDependencies(TypeElement type) {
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
        return constructor.getParameters().stream()
                .map(parameter -> types.erasure(parameter.asType()).toString())
                .toList();
    }

    private List<RouteModel> routesOf(TypeElement controller) {
        List<RouteModel> routes = new ArrayList<>();
        for (Element element : controller.getEnclosedElements()) {
            Get annotation = element.getAnnotation(Get.class);
            if (annotation == null) continue;
            RouteModel route = validRoute(element, annotation);
            if (route != null) routes.add(route);
        }
        routes.sort(Comparator.comparing(RouteModel::path));
        return List.copyOf(routes);
    }

    private RouteModel validRoute(Element element, Get annotation) {
        if (!(element instanceof ExecutableElement method)
                || !method.getModifiers().contains(Modifier.PUBLIC)) {
            diagnostics.error(element, "@Get methods must be public");
            return null;
        }
        if (!types.isSameType(method.getReturnType(), responseType)) {
            diagnostics.error(method, "@Get methods must return HttpResponse");
            return null;
        }
        List<? extends VariableElement> parameters = method.getParameters();
        if (parameters.size() > 1 || (parameters.size() == 1
                && !types.isSameType(parameters.getFirst().asType(), requestType))) {
            diagnostics.error(method, "@Get methods accept either no arguments or one HttpRequest");
            return null;
        }
        if (!annotation.value().startsWith("/")) {
            diagnostics.error(method, "@Get path must start with '/'");
            return null;
        }
        return new RouteModel(annotation.value(), method.getSimpleName().toString(), parameters.size() == 1);
    }

    private void validateRouteOwnership(RoundEnvironment round) {
        for (Element route : round.getElementsAnnotatedWith(Get.class)) {
            if (route.getEnclosingElement().getAnnotation(Controller.class) == null)
                diagnostics.error(route, "@Get methods must belong to a @Controller");
        }
    }

    private void validateUniqueRoutes(Iterable<BeanModel> beans) {
        Map<String, BeanModel> owners = new LinkedHashMap<>();
        for (BeanModel bean : beans) {
            for (RouteModel route : bean.routes()) {
                BeanModel previous = owners.putIfAbsent(route.path(), bean);
                if (previous != null)
                    diagnostics.error(bean.origin(), "duplicate GET route " + route.path()
                            + " in " + previous.typeName() + " and " + bean.typeName());
            }
        }
    }
}
