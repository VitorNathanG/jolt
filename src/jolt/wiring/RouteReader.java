package jolt.wiring;

import java.lang.annotation.Annotation;
import java.lang.annotation.Repeatable;
import java.lang.classfile.AnnotationValue;
import java.lang.classfile.Signature;
import java.lang.classfile.Signature.ArrayTypeSig;
import java.lang.classfile.Signature.BaseTypeSig;
import java.lang.classfile.Signature.ClassTypeSig;
import java.lang.classfile.Signature.TypeArg;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import jolt.api.Service;
import jolt.model.Dependency;
import jolt.model.Position;
import jolt.web.Body;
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
    private static final ClassDesc REQUEST = Bytecode.typeOf(HttpRequest.class);
    private static final ClassDesc RESPONSE = Bytecode.typeOf(HttpResponse.class);
    private static final ClassDesc ROUTE_SOURCE = Bytecode.typeOf(RouteSource.class);
    private static final List<RouteAnnotation> ROUTES = List.of(
            new RouteAnnotation("GET", Get.class),
            new RouteAnnotation("POST", Post.class),
            new RouteAnnotation("PUT", Put.class),
            new RouteAnnotation("PATCH", Patch.class),
            new RouteAnnotation("DELETE", Delete.class));

    private record RouteAnnotation(String httpMethod, Class<? extends Annotation> single) {
        /** The annotation that the compiler writes instead if this one is repeated. */
        Class<? extends Annotation> repeated() { return single.getAnnotation(Repeatable.class).value(); }
    }

    private record RouteDeclaration(String httpMethod, String path) {}

    private final ClassFinder classes;
    private final ModuleErrors errors;
    private final TypeRules rules;
    private final PositionReader positions;

    RouteReader(ClassFinder classes, TypeRules rules, PositionReader positions, ModuleErrors errors) {
        this.classes = classes;
        this.rules = rules;
        this.positions = positions;
        this.errors = errors;
    }

    /** The controllers among the objects that have routes. */
    List<ControllerModel> read(List<CompiledClass> ownClasses, Collection<BeanModel> beans) {
        List<ControllerModel> controllers = new ArrayList<>();
        for (BeanModel bean : beans) {
            CompiledClass type = bean.origin();
            rejectRouteSource(type);
            // A class with both roles is already reported.
            if (!type.has(Controller.class) || type.has(Service.class)) continue;
            List<RouteModel> routes = routesOf(type);
            if (!routes.isEmpty()) controllers.add(new ControllerModel(bean, positions.startOf(type), routes));
        }
        validateRouteOwnership(ownClasses);
        validateUniqueRoutes(controllers);
        return List.copyOf(controllers);
    }

    /** The routes would not be part of the model, so that a changed one could stay in use. */
    private void rejectRouteSource(CompiledClass type) {
        if (rules.isSubtype(type.type(), ROUTE_SOURCE, type.binaryName()))
            errors.add(type, "a service or controller cannot implement " + RouteSource.class.getName());
    }

    private List<RouteModel> routesOf(CompiledClass controller) {
        List<RouteModel> routes = new ArrayList<>();
        CodecModel defaultConsumes = codecOf(controller, controller, Consumes.class,
                () -> positions.of(controller, Consumes.class));
        CodecModel defaultProduces = codecOf(controller, controller, Produces.class,
                () -> positions.of(controller, Produces.class));
        for (CompiledMethod method : controller.methods()) {
            List<RouteDeclaration> declarations = routeDeclarations(method);
            if (!declarations.isEmpty()) routes.addAll(validRoutes(method, declarations, defaultConsumes, defaultProduces));
        }
        routes.sort(Comparator.comparing(RouteModel::path)
                .thenComparing(RouteModel::httpMethod).thenComparing(RouteModel::method));
        return List.copyOf(routes);
    }

    private List<RouteModel> validRoutes(CompiledMethod method, List<RouteDeclaration> declarations,
                                         CodecModel defaultConsumes, CodecModel defaultProduces) {
        if (!method.isPublic()) {
            errors.add(method, "route methods must be public");
            return List.of();
        }
        if (!(method.signature().result() instanceof ClassTypeSig response) || !response.classDesc().equals(RESPONSE)) {
            errors.add(method, "route methods must return HttpResponse<T>");
            return List.of();
        }
        if (response.typeArgs().isEmpty()) {
            errors.add(method, "route methods must declare the HttpResponse body type");
            return List.of();
        }

        CodecModel consumes = codecOf(method, method.owner(), Consumes.class, () -> positions.of(method, Consumes.class));
        CodecModel produces = codecOf(method, method.owner(), Produces.class, () -> positions.of(method, Produces.class));
        consumes = consumes == null ? defaultConsumes : consumes;
        produces = produces == null ? defaultProduces : produces;

        List<ParameterModel> parameters = parametersOf(method, consumes);
        if (parameters == null) return List.of();
        TypeArg body = response.typeArgs().getFirst();
        BodyType responseBodyType = null;
        if (!isBytes(body)) {
            responseBodyType = responseBodyType(method, body);
            if (responseBodyType == null) return List.of();
            if (produces == null) {
                errors.add(method, "typed HttpResponse bodies require @Produces");
                return List.of();
            }
        }

        List<RouteModel> routes = new ArrayList<>();
        for (RouteDeclaration declaration : declarations) {
            if (!declaration.path().startsWith("/")) {
                errors.add(method, "route path must start with '/'");
                continue;
            }
            routes.add(new RouteModel(declaration.httpMethod(), declaration.path(), method.name(), method.isStatic(),
                    parameters, consumes, produces, responseBodyType));
        }
        return routes;
    }

    /** Returns null after reporting why the parameters cannot be passed. */
    private List<ParameterModel> parametersOf(CompiledMethod method, CodecModel consumes) {
        List<CompiledParameter> declared = method.parameters();
        if (declared.size() > 2) {
            errors.add(method, "route methods accept at most one HttpRequest and one @Body parameter");
            return null;
        }
        boolean hasRequest = false;
        boolean hasBody = false;
        List<ParameterModel> parameters = new ArrayList<>();
        for (CompiledParameter parameter : declared) {
            Signature type = parameter.type();
            boolean request = type instanceof ClassTypeSig named && named.classDesc().equals(REQUEST);
            boolean body = parameter.has(Body.class);
            if (request && body) {
                errors.add(parameter, "HttpRequest must not be annotated @Body");
                return null;
            }
            if (request) {
                if (hasRequest) {
                    errors.add(parameter, "route methods accept only one HttpRequest");
                    return null;
                }
                hasRequest = true;
                parameters.add(new ParameterModel(ParameterKind.REQUEST, TypeRules.bodyTypeOf(type)));
                continue;
            }
            if (!body) {
                errors.add(parameter, "non-HttpRequest route parameters must be annotated @Body");
                return null;
            }
            if (hasBody) {
                errors.add(parameter, "route methods accept only one @Body parameter");
                return null;
            }
            hasBody = true;
            ParameterKind kind = bodyKind(type);
            if (kind == ParameterKind.TYPED_BODY) {
                if (!TypeRules.isConcrete(type)) {
                    errors.add(parameter, "@Body types must not contain unresolved type variables");
                    return null;
                }
                if (consumes == null) {
                    errors.add(parameter, "typed @Body parameters require @Consumes");
                    return null;
                }
            }
            if (!rules.isAccessible(type, method.owner().binaryName())) {
                errors.add(parameter, "@Body types must be accessible from the generated module bootstrap");
                return null;
            }
            parameters.add(new ParameterModel(kind, TypeRules.bodyTypeOf(type)));
        }
        return List.copyOf(parameters);
    }

    private static ParameterKind bodyKind(Signature type) {
        if (type instanceof ArrayTypeSig array && array.componentSignature() instanceof BaseTypeSig base
                && base.baseType() == 'B') return ParameterKind.RAW_BYTES;
        if (type instanceof ClassTypeSig named && named.classDesc().equals(ConstantDescs.CD_String))
            return ParameterKind.RAW_STRING;
        return ParameterKind.TYPED_BODY;
    }

    private static boolean isBytes(TypeArg body) {
        return !TypeRules.isWildcard(body) && bodyKind(((TypeArg.Bounded) body).boundType()) == ParameterKind.RAW_BYTES;
    }

    /** Returns null after reporting why the body cannot be converted. */
    private BodyType responseBodyType(CompiledMethod method, TypeArg argument) {
        if (TypeRules.isWildcard(argument)) {
            errors.add(method, "the top-level HttpResponse body type must not be a wildcard");
            return null;
        }
        Signature body = ((TypeArg.Bounded) argument).boundType();
        if (!TypeRules.isConcrete(body)) {
            errors.add(method, "HttpResponse body types must not contain unresolved type variables");
            return null;
        }
        if (!rules.isAccessible(body, method.owner().binaryName())) {
            errors.add(method, "HttpResponse body types must be accessible from the generated module bootstrap");
            return null;
        }
        return TypeRules.bodyTypeOf(body);
    }

    /** Returns null if the declaration has no such annotation, or after reporting why the codec cannot be used. */
    private CodecModel codecOf(Declaration declaration, CompiledClass user, Class<? extends Annotation> annotation,
                               Supplier<Position> position) {
        Optional<AnnotationValue> value = declaration.valueOf(annotation);
        if (value.isEmpty()) return null;
        ClassDesc type = ((AnnotationValue.OfClass) value.get()).classSymbol();
        CompiledClass codec = classes.find(type, user.binaryName());
        if (!codec.isOrdinary() || codec.isAbstract()) {
            errors.add(declaration, "format codec must be a concrete BodyCodec class");
            return null;
        }
        if (!rules.isAccessible(codec)) {
            errors.add(declaration, "format codec must be accessible from the generated module bootstrap");
            return null;
        }
        if (classes.isOwn(codec) && !codec.has(Service.class) && !codec.has(Controller.class)) {
            errors.add(declaration, "a same-module format codec must be a @Service or @Controller bean");
            return null;
        }
        return new CodecModel(type, new Dependency(Dependency.Kind.CLASS, codec.binaryName(), position.get()));
    }

    private static List<RouteDeclaration> routeDeclarations(CompiledMethod method) {
        List<RouteDeclaration> routes = new ArrayList<>();
        for (RouteAnnotation route : ROUTES) {
            method.valueOf(route.single()).ifPresent(path -> routes.add(routeAt(route, path)));
            method.valueOf(route.repeated()).ifPresent(repeated -> {
                for (AnnotationValue single : ((AnnotationValue.OfArray) repeated).values())
                    routes.add(routeAt(route,
                            ((AnnotationValue.OfAnnotation) single).annotation().elements().getFirst().value()));
            });
        }
        return List.copyOf(routes);
    }

    private static RouteDeclaration routeAt(RouteAnnotation route, AnnotationValue path) {
        return new RouteDeclaration(route.httpMethod(), ((AnnotationValue.OfString) path).stringValue());
    }

    private void validateRouteOwnership(List<CompiledClass> ownClasses) {
        for (CompiledClass type : ownClasses)
            if (!type.has(Controller.class))
                type.methods().stream().filter(method -> !routeDeclarations(method).isEmpty())
                        .forEach(method -> errors.add(method, "route methods must belong to a @Controller"));
    }

    private void validateUniqueRoutes(List<ControllerModel> controllers) {
        Map<String, ControllerModel> owners = new LinkedHashMap<>();
        for (ControllerModel controller : controllers) {
            for (RouteModel route : controller.routes()) {
                String key = route.httpMethod() + " " + route.path();
                ControllerModel previous = owners.putIfAbsent(key, controller);
                if (previous != null)
                    errors.add(controller.bean().origin(), "duplicate route " + key
                            + " in " + previous.bean().typeName() + " and " + controller.bean().typeName());
            }
        }
    }
}
