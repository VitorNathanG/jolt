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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.stream.Stream;
import javax.lang.model.SourceVersion;
import jolt.api.Default;
import jolt.api.Service;
import jolt.model.Dependency;
import jolt.model.Position;
import jolt.spi.Setting;
import jolt.web.Body;
import jolt.web.Consumes;
import jolt.web.Controller;
import jolt.web.CookieValue;
import jolt.web.Delete;
import jolt.web.Get;
import jolt.web.HeaderValue;
import jolt.web.HttpHeaders;
import jolt.web.HttpRequest;
import jolt.web.HttpResponse;
import jolt.web.Patch;
import jolt.web.PathValue;
import jolt.web.Post;
import jolt.web.Produces;
import jolt.web.Put;
import jolt.web.QueryValue;
import jolt.web.spi.RequestValue;
import jolt.web.spi.RoutePath;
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
    /** The annotations of which every parameter has one, except the request. */
    private static final List<Class<? extends Annotation>> PARAMETERS = List.of(Body.class, PathValue.class, QueryValue.class,
            HeaderValue.class, CookieValue.class);
    private static final String VALUE_TYPES = "String, boolean, int, long, double, Duration, URI, UUID or enum";

    private record RouteAnnotation(String httpMethod, Class<? extends Annotation> single) {
        /** The annotation that the compiler writes instead if this one is repeated. */
        Class<? extends Annotation> repeated() { return single.getAnnotation(Repeatable.class).value(); }
    }

    private record RouteDeclaration(String httpMethod, String path) {}

    private record Endpoint(String httpMethod, RoutePath path) {}

    private final ClassFinder classes;
    private final ModuleErrors errors;
    private final TypeRules rules;
    private final ConfigurationReader configurations;
    private final JsonTypeReader json;
    private final PositionReader positions;

    RouteReader(ClassFinder classes, TypeRules rules, ConfigurationReader configurations, JsonTypeReader json,
                PositionReader positions, ModuleErrors errors) {
        this.classes = classes;
        this.rules = rules;
        this.configurations = configurations;
        this.json = json;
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
        rejectDefaultsOutsideRoutes(ownClasses);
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
        routes.sort(Comparator.comparing((RouteModel route) -> route.path().toString())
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

        // Null means that the generated JSON is used.
        CodecModel consumes = codecOf(method, method.owner(), Consumes.class, () -> positions.of(method, Consumes.class));
        CodecModel produces = codecOf(method, method.owner(), Produces.class, () -> positions.of(method, Produces.class));
        consumes = consumes == null ? defaultConsumes : consumes;
        produces = produces == null ? defaultProduces : produces;

        List<Endpoint> endpoints = declarations.stream().flatMap(declaration -> endpointOf(method, declaration).stream()).toList();
        List<ParameterModel> parameters =
                parametersOf(method, consumes, endpoints.stream().map(Endpoint::path).distinct().toList());
        if (parameters.size() < method.parameters().size()) return List.of();
        Optional<BodyConversion> body = responseOf(method, response.typeArgs().getFirst(), produces);
        if (body.isEmpty()) return List.of();

        List<CodecModel> codecs = Stream.of(consumes, produces).filter(Objects::nonNull).toList();
        List<RouteModel> routes = new ArrayList<>();
        for (Endpoint endpoint : endpoints)
            routes.add(new RouteModel(endpoint.httpMethod(), endpoint.path(), method.name(), method.isStatic(),
                    parameters, body.get(), codecs));
        return routes;
    }

    private Optional<Endpoint> endpointOf(CompiledMethod method, RouteDeclaration declaration) {
        if (!declaration.path().startsWith("/")) {
            errors.add(method, "route path must start with '/'");
            return Optional.empty();
        }
        RoutePath path = RoutePath.of(declaration.path());
        Optional<String> problem = problemWith(path);
        problem.ifPresent(message -> errors.add(method, message));
        return problem.isPresent() ? Optional.empty() : Optional.of(new Endpoint(declaration.httpMethod(), path));
    }

    private static Optional<String> problemWith(RoutePath path) {
        List<String> names = path.parameters();
        if (path.literals().stream().anyMatch(literal -> literal.contains("{") || literal.contains("}"))
                || !names.stream().allMatch(SourceVersion::isIdentifier))
            return Optional.of("the path " + path + " has an invalid parameter: it must be a whole segment with the form {name},"
                    + " whose name is a Java identifier");
        return names.stream().filter(name -> names.indexOf(name) < names.lastIndexOf(name)).findFirst()
                .map(name -> "the path " + path + " has several parameters named " + name);
    }

    /** Leaves out a parameter after reporting why it cannot be passed. */
    private List<ParameterModel> parametersOf(CompiledMethod method, CodecModel consumes, List<RoutePath> paths) {
        List<ParameterModel> parameters = new ArrayList<>();
        Set<Class<?>> found = new HashSet<>();
        for (CompiledParameter parameter : method.parameters()) {
            List<Class<? extends Annotation>> annotations = PARAMETERS.stream().filter(parameter::has).toList();
            if (parameter.erasure().equals(REQUEST)) {
                if (!annotations.isEmpty())
                    errors.add(parameter, "an HttpRequest must not have @" + annotations.getFirst().getSimpleName());
                else if (parameter.has(Default.class)) errors.add(parameter, ConfigurationReader.MISPLACED_DEFAULT);
                else if (!found.add(HttpRequest.class)) errors.add(parameter, "route methods accept only one HttpRequest");
                else parameters.add(new ParameterModel.OfRequest());
            } else if (annotations.size() != 1) {
                errors.add(parameter, "a route parameter must be an HttpRequest, or have exactly one of @Body, @PathValue,"
                        + " @QueryValue, @HeaderValue and @CookieValue");
            } else if (parameter.has(PathValue.class)) {
                pathValueOf(parameter, paths).ifPresent(parameters::add);
            } else if (parameter.has(QueryValue.class)) {
                valueOf(parameter, RequestValue.Source.QUERY, QueryValue.class).ifPresent(parameters::add);
            } else if (parameter.has(HeaderValue.class)) {
                valueOf(parameter, RequestValue.Source.HEADER, HeaderValue.class).ifPresent(parameters::add);
            } else if (parameter.has(CookieValue.class)) {
                valueOf(parameter, RequestValue.Source.COOKIE, CookieValue.class).ifPresent(parameters::add);
            } else if (parameter.has(Default.class)) {
                errors.add(parameter, ConfigurationReader.MISPLACED_DEFAULT);
            } else if (!found.add(Body.class)) {
                errors.add(parameter, "route methods accept only one @Body parameter");
            } else {
                bodyOf(parameter, consumes).ifPresent(parameters::add);
            }
        }
        return List.copyOf(parameters);
    }

    private Optional<ParameterModel> pathValueOf(CompiledParameter parameter, List<RoutePath> paths) {
        String name = parameter.textOf(PathValue.class).orElseThrow();
        List<RoutePath> incomplete = paths.stream().filter(path -> !path.parameters().contains(name)).toList();
        if (!incomplete.isEmpty()) {
            incomplete.forEach(path -> errors.add(parameter, "the path " + path + " has no parameter named " + name));
            return Optional.empty();
        }
        Optional<ComponentType> type = valueTypeOf(parameter).filter(found -> found.shape() == Setting.Shape.ONE);
        if (type.isEmpty()) return error(parameter, "a path value must be a " + VALUE_TYPES);
        if (!isAccessible(type.get()))
            return error(parameter, "the enum of a path value must be accessible from the generated module bootstrap");
        if (parameter.has(Default.class)) return error(parameter, "a path value cannot have a default");
        return Optional.of(new ParameterModel.OfValue(RequestValue.Source.PATH, name, type.get(), parameter.erasure(),
                Optional.empty()));
    }

    /** A value that a request can lack. */
    private Optional<ParameterModel> valueOf(CompiledParameter parameter, RequestValue.Source source,
                                             Class<? extends Annotation> annotation) {
        boolean query = source == RequestValue.Source.QUERY;
        String term = source.name().toLowerCase(Locale.ROOT);
        String name = parameter.textOf(annotation).orElseThrow();
        if (query && name.isEmpty()) return error(parameter, "the name of a query value must not be empty");
        if (!query && !HttpHeaders.isName(name))
            return error(parameter, "\"" + name + "\" is not a valid " + term + " name");
        // A proxy can join several headers with one name, so a List could not have their values reliably.
        Optional<ComponentType> found = valueTypeOf(parameter).filter(type -> query || type.shape() != Setting.Shape.LIST);
        if (found.isEmpty()) return error(parameter, "a " + term + " value must be a " + VALUE_TYPES
                + (query ? ", or a List or Optional of one of these" : ", or an Optional of one of these"));
        ComponentType type = found.get();
        if (!isAccessible(type)) return error(parameter,
                "the enum of a " + term + " value must be accessible from the generated module bootstrap");
        Optional<String> defaultText = parameter.textOf(Default.class);
        if (defaultText.isPresent() && type.shape() != Setting.Shape.ONE)
            return error(parameter, type.shape() == Setting.Shape.LIST ? "a List of query values cannot have a default"
                    : "an Optional cannot have a default");
        Optional<String> problem = defaultText.flatMap(text -> type.problemWithDefault(name, text));
        if (problem.isPresent())
            return error(parameter, "the default of " + source.describe(name) + " " + problem.get());
        return Optional.of(new ParameterModel.OfValue(source, name, type, parameter.erasure(), defaultText));
    }

    /** The type of a parameter that a text can have. A client must not choose files, so a Path cannot. */
    private Optional<ComponentType> valueTypeOf(CompiledParameter parameter) {
        return configurations.typeOf(parameter.type(), parameter.erasure(), parameter.method().owner().binaryName())
                .filter(type -> type.type() != Setting.Basic.PATH);
    }

    private boolean isAccessible(ComponentType type) { return type.constants().map(rules::isAccessible).orElse(true); }

    private Optional<ParameterModel> bodyOf(CompiledParameter parameter, CodecModel consumes) {
        Signature type = parameter.type();
        String user = parameter.method().owner().binaryName();
        Optional<BodyConversion> conversion = rawConversionOf(type);
        if (conversion.isEmpty()) {
            if (!TypeRules.isConcrete(type))
                return error(parameter, "@Body types must not contain unresolved type variables");
            if (consumes == null) conversion = jsonOf(parameter, type, user, Consumes.class);
            else if (!rules.isAccessible(type, user))
                return error(parameter, "@Body types must be accessible from the generated module bootstrap");
            else conversion = Optional.of(new BodyConversion.ByCodec(consumes, TypeRules.bodyTypeOf(type)));
        }
        return conversion.map(found -> new ParameterModel.OfBody(parameter.erasure(), found));
    }

    /** Is empty after reporting why no code can be generated. */
    private Optional<BodyConversion> jsonOf(Declaration declaration, Signature type, String user,
                                            Class<? extends Annotation> alternative) {
        try {
            return Optional.of(new BodyConversion.AsJson(json.read(type, user).boxed()));
        } catch (JsonTypeReader.UnsupportedTypeException e) {
            errors.add(declaration, e.getMessage() + ", or @" + alternative.getSimpleName() + " must name a BodyCodec");
            return Optional.empty();
        }
    }

    private <T> Optional<T> error(Declaration declaration, String message) {
        errors.add(declaration, message);
        return Optional.empty();
    }

    private static Optional<BodyConversion> rawConversionOf(Signature type) {
        if (type instanceof ArrayTypeSig array && array.componentSignature() instanceof BaseTypeSig base
                && base.baseType() == 'B') return Optional.of(BodyConversion.Raw.BYTES);
        return isClass(type, ConstantDescs.CD_String) ? Optional.of(BodyConversion.Raw.TEXT) : Optional.empty();
    }

    private static boolean isClass(Signature type, ClassDesc expected) {
        return type instanceof ClassTypeSig named && named.classDesc().equals(expected);
    }

    /** Is empty after reporting why the body cannot be converted. */
    private Optional<BodyConversion> responseOf(CompiledMethod method, TypeArg argument, CodecModel produces) {
        if (TypeRules.isWildcard(argument)) return error(method, "the top-level HttpResponse body type must not be a wildcard");
        Signature body = ((TypeArg.Bounded) argument).boundType();
        Optional<BodyConversion> raw = rawConversionOf(body);
        if (raw.isPresent() && raw.get() == BodyConversion.Raw.BYTES) return raw;
        if (!TypeRules.isConcrete(body))
            return error(method, "HttpResponse body types must not contain unresolved type variables");
        String user = method.owner().binaryName();
        if (produces != null) return rules.isAccessible(body, user)
                ? Optional.of(new BodyConversion.ByCodec(produces, TypeRules.bodyTypeOf(body)))
                : error(method, "HttpResponse body types must be accessible from the generated module bootstrap");
        // As JSON, a text would have quotes, although the text of a request is passed as it is.
        if (raw.isPresent()) return error(method, "an HttpResponse<String> needs @Produces:"
                + " without a BodyCodec, use HttpResponse<byte[]> with HttpResponse.text");
        if (isClass(body, ConstantDescs.CD_Void)) return error(method, "an HttpResponse<Void> needs @Produces:"
                + " without a BodyCodec, use HttpResponse<byte[]>");
        return jsonOf(method, body, user, Produces.class);
    }

    /**
     * Returns null only if the declaration has no such annotation. A codec that cannot be used is still returned after the
     * error, which prevents the generation, so that the types of its routes are not also reported as unsupported in JSON.
     */
    private CodecModel codecOf(Declaration declaration, CompiledClass user, Class<? extends Annotation> annotation,
                               Supplier<Position> position) {
        Optional<AnnotationValue> value = declaration.valueOf(annotation);
        if (value.isEmpty()) return null;
        ClassDesc type = ((AnnotationValue.OfClass) value.get()).classSymbol();
        CompiledClass codec = classes.find(type, user.binaryName());
        if (!codec.isOrdinary() || codec.isAbstract())
            errors.add(declaration, "format codec must be a concrete BodyCodec class");
        else if (!rules.isAccessible(codec))
            errors.add(declaration, "format codec must be accessible from the generated module bootstrap");
        else if (classes.isOwn(codec) && !codec.has(Service.class) && !codec.has(Controller.class))
            errors.add(declaration, "a same-module format codec must be a @Service or @Controller bean");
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

    /** Those at parameters of routes are already checked. */
    private void rejectDefaultsOutsideRoutes(List<CompiledClass> ownClasses) {
        for (CompiledClass type : ownClasses)
            type.methods().stream().filter(method -> method.hasOnParameter(Default.class))
                    .filter(method -> !hasOnlyDefaultsOfComponents(method) && routeDeclarations(method).isEmpty())
                    .forEach(method -> errors.add(method, ConfigurationReader.MISPLACED_DEFAULT));
    }

    /** The compiler copies the annotations of the components of a record to its constructor, unless the source has its parameters. */
    private static boolean hasOnlyDefaultsOfComponents(CompiledMethod method) {
        if (!method.isCanonicalConstructor()) return false;
        List<CompiledComponent> components = method.owner().components();
        return method.parameters().stream().filter(parameter -> parameter.has(Default.class))
                .allMatch(parameter -> components.get(parameter.index()).has(Default.class));
    }

    private void validateUniqueRoutes(List<ControllerModel> controllers) {
        Map<String, TreeMap<RoutePath, ControllerModel>> owners = new HashMap<>();
        for (ControllerModel controller : controllers) {
            for (RouteModel route : controller.routes()) {
                TreeMap<RoutePath, ControllerModel> paths =
                        owners.computeIfAbsent(route.httpMethod(), _ -> new TreeMap<>(RoutePath.BY_PRIORITY));
                ControllerModel previous = paths.putIfAbsent(route.path(), controller);
                if (previous != null)
                    errors.add(controller.bean().origin(), RoutePath.duplicate(route.httpMethod(),
                            paths.floorKey(route.path()), previous.bean().typeName(), route.path(),
                            controller.bean().typeName()));
            }
        }
    }
}
