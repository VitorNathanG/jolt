package jolt.processor;

import java.lang.annotation.Annotation;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
import jolt.api.Service;
import jolt.model.Dependency;
import jolt.web.Body;
import jolt.web.BodyCodec;
import jolt.web.Consumes;
import jolt.web.Controller;
import jolt.web.Delete;
import jolt.web.Get;
import jolt.web.HttpRequest;
import jolt.web.HttpResponse;
import jolt.web.Patch;
import jolt.web.Post;
import jolt.web.Produces;
import jolt.web.Put;
import jolt.web.spi.RouteSource;

/** Reads and validates the routes of the controllers of a module. */
final class RouteReader {
    private final Types types;
    private final Elements elements;
    private final TypeMirror requestType;
    private final TypeMirror responseType;
    private final TypeMirror bodyCodecType;
    private final TypeMirror routeSourceType;
    private final TypeMirror stringType;
    private final ProcessorDiagnostics diagnostics;
    private final ModuleElement module;
    private final TypeRules rules;
    private final PositionReader positions;

    /** The module must read the framework, whose types are looked up here. */
    RouteReader(Types types, Elements elements, TypeRules rules, PositionReader positions,
                ProcessorDiagnostics diagnostics, ModuleElement module) {
        this.types = types;
        this.elements = elements;
        this.requestType = elements.getTypeElement(HttpRequest.class.getName()).asType();
        this.responseType = elements.getTypeElement(HttpResponse.class.getName()).asType();
        this.bodyCodecType = elements.getTypeElement(BodyCodec.class.getName()).asType();
        this.routeSourceType = elements.getTypeElement(RouteSource.class.getName()).asType();
        this.stringType = elements.getTypeElement(String.class.getName()).asType();
        this.rules = rules;
        this.positions = positions;
        this.diagnostics = diagnostics;
        this.module = module;
    }

    static Set<? extends Element> controllersIn(RoundEnvironment round) {
        return round.getElementsAnnotatedWith(Controller.class);
    }

    /** The controllers among the objects that have routes. */
    List<ControllerModel> read(RoundEnvironment round, Collection<BeanModel> beans) {
        List<ControllerModel> controllers = new ArrayList<>();
        for (BeanModel bean : beans) {
            rejectRouteSource(bean.origin());
            // A class with both roles is already reported.
            if (bean.origin().getAnnotation(Controller.class) == null
                    || bean.origin().getAnnotation(Service.class) != null) continue;
            List<RouteModel> routes = routesOf(bean.origin());
            if (!routes.isEmpty()) controllers.add(new ControllerModel(bean, positions.of(bean.origin()), routes));
        }
        validateRouteOwnership(round);
        validateUniqueRoutes(controllers);
        return List.copyOf(controllers);
    }

    /** The routes would not be part of the model, so that a changed one could stay in use. */
    private void rejectRouteSource(TypeElement type) {
        if (types.isAssignable(types.erasure(type.asType()), routeSourceType))
            diagnostics.error(type, "a service or controller cannot implement " + routeSourceType);
    }

    private List<RouteModel> routesOf(TypeElement controller) {
        List<RouteModel> routes = new ArrayList<>();
        CodecModel defaultConsumes = codecOf(controller, Consumes.class);
        CodecModel defaultProduces = codecOf(controller, Produces.class);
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
                                         CodecModel defaultConsumes, CodecModel defaultProduces) {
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

        CodecModel consumes = codecOf(method, Consumes.class);
        CodecModel produces = codecOf(method, Produces.class);
        consumes = consumes == null ? defaultConsumes : consumes;
        produces = produces == null ? defaultProduces : produces;

        List<ParameterModel> parameters = parametersOf(method, consumes);
        if (parameters == null) return List.of();
        BodyType responseBodyType = responseBodyType(method);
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
                    method.getSimpleName().toString(), method.getModifiers().contains(Modifier.STATIC),
                    parameters, consumes, produces, responseBodyType));
        }
        return routes;
    }

    private List<ParameterModel> parametersOf(ExecutableElement method, CodecModel consumes) {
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
                parameters.add(new ParameterModel(ParameterKind.REQUEST, rules.bodyTypeOf(parameter.asType())));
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
            parameters.add(new ParameterModel(kind, rules.bodyTypeOf(type)));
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

    private BodyType responseBodyType(ExecutableElement method) {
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
        return rules.bodyTypeOf(body);
    }

    private boolean isRawResponse(TypeMirror returnType) {
        if (!(returnType instanceof DeclaredType declared)) return false;
        if (declared.getTypeArguments().isEmpty()) return false;
        return rawBodyKind(declared.getTypeArguments().getFirst()) == ParameterKind.RAW_BYTES;
    }

    private CodecModel codecOf(Element element, Class<? extends Annotation> annotationType) {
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
            // It is not missing, so that is not reported. It has no class, but nothing is generated.
            return codecModel(ConstantDescs.CD_Object, codec, element, annotationType);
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
        if (elements.getModuleOf(codecElement).equals(module)
                && codecElement.getAnnotation(Service.class) == null
                && codecElement.getAnnotation(Controller.class) == null) {
            diagnostics.error(element, "a same-module format codec must be a @Service or @Controller bean");
            return null;
        }
        return codecModel(rules.classOf(codec), types.erasure(codec), element, annotationType);
    }

    private CodecModel codecModel(ClassDesc type, TypeMirror codec, Element element,
                                  Class<? extends Annotation> annotationType) {
        return new CodecModel(type, new Dependency(
                Dependency.Kind.CLASS, rules.binaryNameOf(codec), positions.of(element, annotationType)));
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

    private void validateUniqueRoutes(List<ControllerModel> controllers) {
        Map<String, ControllerModel> owners = new LinkedHashMap<>();
        for (ControllerModel controller : controllers) {
            for (RouteModel route : controller.routes()) {
                String key = route.httpMethod() + " " + route.path();
                ControllerModel previous = owners.putIfAbsent(key, controller);
                if (previous != null)
                    diagnostics.error(controller.bean().origin(), "duplicate route " + key
                            + " in " + previous.bean().typeName() + " and " + controller.bean().typeName());
            }
        }
    }

    private record RouteDeclaration(String httpMethod, String path) {}
}
