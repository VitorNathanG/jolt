package jolt.processor;

import jolt.api.Body;
import jolt.api.BodyCodec;
import jolt.api.Consumes;
import jolt.api.Controller;
import jolt.api.Delete;
import jolt.api.Direct;
import jolt.api.Get;
import jolt.api.HttpRequest;
import jolt.api.HttpResponse;
import jolt.api.Patch;
import jolt.api.Post;
import jolt.api.Produces;
import jolt.api.Put;
import jolt.api.Service;

import javax.annotation.processing.RoundEnvironment;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.ModuleElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.MirroredTypeException;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.ElementFilter;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import java.lang.annotation.Annotation;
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
    private final Elements elements;
    private final TypeMirror requestType;
    private final TypeMirror responseType;
    private final TypeMirror bodyCodecType;
    private final TypeMirror stringType;
    private final ProcessorDiagnostics diagnostics;
    private final String moduleName;
    private final TypeRules rules;
    private final ReferenceReader references;

    /** The module must read the framework, whose types are looked up here. */
    ApplicationModelReader(Types types, Elements elements, ProcessorDiagnostics diagnostics, ModuleElement module) {
        this.types = types;
        this.elements = elements;
        this.requestType = elements.getTypeElement(HttpRequest.class.getName()).asType();
        this.responseType = elements.getTypeElement(HttpResponse.class.getName()).asType();
        this.bodyCodecType = elements.getTypeElement(BodyCodec.class.getName()).asType();
        this.stringType = elements.getTypeElement(String.class.getName()).asType();
        this.diagnostics = diagnostics;
        moduleName = module.getQualifiedName().toString();
        rules = new TypeRules(elements, module);
        references = new ReferenceReader(types, elements, rules, diagnostics);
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
            List<DependencyModel> dependencies = constructorDependencies(type);
            if (dependencies == null) continue;
            beans.put(typeName, new BeanModel(type, typeName, List.copyOf(references.interfacesOf(type)),
                    dependencies, controller ? routesOf(type) : List.of()));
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
            if (rules.isAccessible(type)) return new DependencyModel.OnClass(rules.nameOf(type));
            diagnostics.error(parameter, "an injected class must be accessible from the generated module bootstrap");
            return null;
        }
        TypeMirror element = listElement(parameter.asType());
        if (element == null) {
            ReferenceModel reference = references.read(parameter, parameter.asType());
            return reference == null ? null : new DependencyModel.OnInterface(reference);
        }
        if (!references.isInterface(types.erasure(element))) {
            diagnostics.error(parameter, "the element type of an injected list must be an interface");
            return null;
        }
        ReferenceModel reference = references.read(parameter, element);
        return reference == null ? null : new DependencyModel.OnAll(reference);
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
        return type == null ? null : new DependencyModel.OnDirect(type);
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

    private List<RouteModel> routesOf(TypeElement controller) {
        List<RouteModel> routes = new ArrayList<>();
        String defaultConsumes = codecType(controller, Consumes.class);
        String defaultProduces = codecType(controller, Produces.class);
        for (Element element : controller.getEnclosedElements()) {
            List<RouteDeclaration> declarations = routeDeclarations(element);
            if (declarations.isEmpty()) continue;
            if (!(element instanceof ExecutableElement method)) {
                diagnostics.error(element, "route annotations must target methods");
                continue;
            }
            routes.addAll(validRoutes(method, declarations, defaultConsumes, defaultProduces));
        }
        routes.sort(Comparator.comparing(RouteModel::path)
                .thenComparing(RouteModel::httpMethod).thenComparing(RouteModel::method));
        return List.copyOf(routes);
    }

    private List<RouteModel> validRoutes(ExecutableElement method, List<RouteDeclaration> declarations,
                                         String defaultConsumes, String defaultProduces) {
        if (!method.getModifiers().contains(Modifier.PUBLIC)) {
            diagnostics.error(method, "route methods must be public");
            return List.of();
        }
        if (!rules.isResolved(method.getReturnType())) {
            diagnostics.errorReportedByCompiler();
            return List.of();
        }
        if (!(method.getReturnType() instanceof DeclaredType declaredResponse)
                || !types.isSameType(types.erasure(declaredResponse), types.erasure(responseType))) {
            diagnostics.error(method, "route methods must return HttpResponse<T>");
            return List.of();
        }
        if (declaredResponse.getTypeArguments().isEmpty()) {
            diagnostics.error(method, "route methods must declare the HttpResponse body type");
            return List.of();
        }

        String consumes = codecType(method, Consumes.class);
        String produces = codecType(method, Produces.class);
        consumes = consumes == null ? defaultConsumes : consumes;
        produces = produces == null ? defaultProduces : produces;

        List<ParameterModel> parameters = parametersOf(method, consumes);
        if (parameters == null) return List.of();
        String responseBodyType = responseBodyType(method);
        if (responseBodyType == null && !isRawResponse(method.getReturnType())) return List.of();
        if (responseBodyType != null && produces == null) {
            diagnostics.error(method, "typed HttpResponse bodies require @Produces");
            return List.of();
        }

        List<RouteModel> routes = new ArrayList<>();
        for (RouteDeclaration declaration : declarations) {
            if (!declaration.path().startsWith("/")) {
                diagnostics.error(method, "route path must start with '/'");
                continue;
            }
            routes.add(new RouteModel(declaration.httpMethod(), declaration.path(),
                    method.getSimpleName().toString(), parameters, consumes, produces, responseBodyType));
        }
        return routes;
    }

    private List<ParameterModel> parametersOf(ExecutableElement method, String consumes) {
        List<? extends VariableElement> declared = method.getParameters();
        if (declared.size() > 2) {
            diagnostics.error(method, "route methods accept at most one HttpRequest and one @Body parameter");
            return null;
        }
        boolean hasRequest = false;
        boolean hasBody = false;
        List<ParameterModel> parameters = new ArrayList<>();
        for (VariableElement parameter : declared) {
            if (!rules.isResolved(parameter.asType())) {
                diagnostics.errorReportedByCompiler();
                return null;
            }
            boolean request = types.isSameType(parameter.asType(), requestType);
            boolean body = parameter.getAnnotation(Body.class) != null;
            if (request && body) {
                diagnostics.error(parameter, "HttpRequest must not be annotated @Body");
                return null;
            }
            if (request) {
                if (hasRequest) {
                    diagnostics.error(parameter, "route methods accept only one HttpRequest");
                    return null;
                }
                hasRequest = true;
                parameters.add(new ParameterModel(ParameterKind.REQUEST, parameter.asType().toString()));
                continue;
            }
            if (!body) {
                diagnostics.error(parameter, "non-HttpRequest route parameters must be annotated @Body");
                return null;
            }
            if (hasBody) {
                diagnostics.error(parameter, "route methods accept only one @Body parameter");
                return null;
            }
            hasBody = true;
            TypeMirror type = parameter.asType();
            ParameterKind kind = rawBodyKind(type);
            if (kind == ParameterKind.TYPED_BODY) {
                if (!rules.isConcrete(type)) {
                    diagnostics.error(parameter, "@Body types must not contain unresolved type variables");
                    return null;
                }
                if (consumes == null) {
                    diagnostics.error(parameter, "typed @Body parameters require @Consumes");
                    return null;
                }
            }
            if (!rules.isAccessible(type)) {
                diagnostics.error(parameter, "@Body types must be accessible from the generated module bootstrap");
                return null;
            }
            parameters.add(new ParameterModel(kind, type.toString()));
        }
        return List.copyOf(parameters);
    }

    private ParameterKind rawBodyKind(TypeMirror type) {
        if (type.getKind() == TypeKind.ARRAY
                && ((ArrayType) type).getComponentType().getKind() == TypeKind.BYTE)
            return ParameterKind.RAW_BYTES;
        if (types.isSameType(type, stringType)) return ParameterKind.RAW_STRING;
        return ParameterKind.TYPED_BODY;
    }

    private String responseBodyType(ExecutableElement method) {
        if (!(method.getReturnType() instanceof DeclaredType response)) return null;
        List<? extends TypeMirror> arguments = response.getTypeArguments();
        if (arguments.isEmpty()) return null;
        TypeMirror body = arguments.getFirst();
        if (rawBodyKind(body) == ParameterKind.RAW_BYTES) return null;
        if (body.getKind() == TypeKind.WILDCARD) {
            diagnostics.error(method, "the top-level HttpResponse body type must not be a wildcard");
            return null;
        }
        if (!rules.isConcrete(body)) {
            diagnostics.error(method, "HttpResponse body types must not contain unresolved type variables");
            return null;
        }
        if (!rules.isAccessible(body)) {
            diagnostics.error(method, "HttpResponse body types must be accessible from the generated module bootstrap");
            return null;
        }
        return body.toString();
    }

    private boolean isRawResponse(TypeMirror returnType) {
        if (!(returnType instanceof DeclaredType declared)) return false;
        if (declared.getTypeArguments().isEmpty()) return false;
        return rawBodyKind(declared.getTypeArguments().getFirst()) == ParameterKind.RAW_BYTES;
    }

    private String codecType(Element element, Class<? extends Annotation> annotationType) {
        TypeMirror codec = null;
        if (annotationType == Consumes.class) {
            Consumes annotation = element.getAnnotation(Consumes.class);
            if (annotation == null) return null;
            try { annotation.value(); } catch (MirroredTypeException e) { codec = e.getTypeMirror(); }
        } else {
            Produces annotation = element.getAnnotation(Produces.class);
            if (annotation == null) return null;
            try { annotation.value(); } catch (MirroredTypeException e) { codec = e.getTypeMirror(); }
        }
        if (codec != null && !rules.isResolved(codec)) {
            diagnostics.errorReportedByCompiler();
            return codec.toString(); // The codec is not missing, so that is not reported.
        }
        if (codec == null || !types.isAssignable(types.erasure(codec), types.erasure(bodyCodecType))) {
            diagnostics.error(element, "format codec must implement BodyCodec");
            return null;
        }
        TypeElement codecElement = (TypeElement) types.asElement(codec);
        if (codecElement.getKind() != ElementKind.CLASS
                || codecElement.getModifiers().contains(Modifier.ABSTRACT)) {
            diagnostics.error(element, "format codec must be a concrete BodyCodec class");
            return null;
        }
        if (!rules.isAccessible(codecElement)) {
            diagnostics.error(element, "format codec must be accessible from the generated module bootstrap");
            return null;
        }
        String codecPackage = elements.getPackageOf(codecElement).getQualifiedName().toString();
        if ((codecPackage.equals(moduleName) || codecPackage.startsWith(moduleName + "."))
                && codecElement.getAnnotation(Service.class) == null
                && codecElement.getAnnotation(Controller.class) == null) {
            diagnostics.error(element, "a same-module format codec must be a @Service or @Controller bean");
            return null;
        }
        return types.erasure(codec).toString();
    }

    private List<RouteDeclaration> routeDeclarations(Element element) {
        List<RouteDeclaration> routes = new ArrayList<>();
        for (Get route : element.getAnnotationsByType(Get.class)) routes.add(new RouteDeclaration("GET", route.value()));
        for (Post route : element.getAnnotationsByType(Post.class)) routes.add(new RouteDeclaration("POST", route.value()));
        for (Put route : element.getAnnotationsByType(Put.class)) routes.add(new RouteDeclaration("PUT", route.value()));
        for (Patch route : element.getAnnotationsByType(Patch.class)) routes.add(new RouteDeclaration("PATCH", route.value()));
        for (Delete route : element.getAnnotationsByType(Delete.class)) routes.add(new RouteDeclaration("DELETE", route.value()));
        return List.copyOf(routes);
    }

    private void validateRouteOwnership(RoundEnvironment round) {
        // Modules and packages can be root elements too, and enclose the same types again.
        ElementFilter.typesIn(round.getRootElements()).forEach(this::validateRouteOwnership);
    }

    private void validateRouteOwnership(Element element) {
        if (!routeDeclarations(element).isEmpty()
                && element.getEnclosingElement().getAnnotation(Controller.class) == null)
            diagnostics.error(element, "route methods must belong to a @Controller");
        for (Element enclosed : element.getEnclosedElements()) validateRouteOwnership(enclosed);
    }

    private void validateUniqueRoutes(Iterable<BeanModel> beans) {
        Map<String, BeanModel> owners = new LinkedHashMap<>();
        for (BeanModel bean : beans) {
            for (RouteModel route : bean.routes()) {
                String key = route.httpMethod() + " " + route.path();
                BeanModel previous = owners.putIfAbsent(key, bean);
                if (previous != null)
                    diagnostics.error(bean.origin(), "duplicate route " + key
                            + " in " + previous.typeName() + " and " + bean.typeName());
            }
        }
    }

    private record RouteDeclaration(String httpMethod, String path) {}
}
