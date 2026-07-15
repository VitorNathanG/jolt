package jolt.processor;

import jolt.api.Controller;
import jolt.api.Get;
import jolt.api.HttpRequest;
import jolt.api.HttpResponse;
import jolt.api.Service;

import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.Filer;
import javax.annotation.processing.Generated;
import javax.annotation.processing.Messager;
import javax.annotation.processing.ProcessingEnvironment;
import javax.annotation.processing.RoundEnvironment;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.Diagnostic;
import javax.tools.JavaFileObject;
import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Generates direct construction and route-registration code for one source module.
 * Nothing produced here requires reflective discovery or invocation at runtime.
 */
public final class JoltProcessor extends AbstractProcessor {
    private Types types;
    private Elements elements;
    private Filer filer;
    private Messager messages;
    private boolean generated;

    @Override
    public synchronized void init(ProcessingEnvironment environment) {
        super.init(environment);
        types = environment.getTypeUtils();
        elements = environment.getElementUtils();
        filer = environment.getFiler();
        messages = environment.getMessager();
    }

    @Override
    public Set<String> getSupportedAnnotationTypes() {
        return Set.of(Service.class.getName(), Controller.class.getName(), Get.class.getName());
    }

    @Override
    public Set<String> getSupportedOptions() { return Set.of("jolt.module"); }

    @Override
    public SourceVersion getSupportedSourceVersion() { return SourceVersion.latestSupported(); }

    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment round) {
        if (generated || round.processingOver()) return false;
        String module = processingEnv.getOptions().get("jolt.module");
        if (module == null || module.isBlank()) {
            error(null, "missing processor option -Ajolt.module=<name>");
            return true;
        }

        Map<String, Bean> beans = new LinkedHashMap<>();
        collect(round.getElementsAnnotatedWith(Service.class), false, beans);
        collect(round.getElementsAnnotatedWith(Controller.class), true, beans);
        for (Element route : round.getElementsAnnotatedWith(Get.class)) {
            if (route.getEnclosingElement().getAnnotation(Controller.class) == null)
                error(route, "@Get methods must belong to a @Controller");
        }
        if (round.errorRaised()) return true;

        List<Bean> order = order(beans);
        if (order == null) return true;
        try {
            generate(module, order);
            generated = true;
        } catch (IOException e) {
            error(null, "cannot generate Jolt module bootstrap: " + e.getMessage());
        }
        return true;
    }

    private void collect(Set<? extends Element> found, boolean controller, Map<String, Bean> beans) {
        for (Element element : found.stream().sorted(Comparator.comparing(Object::toString)).toList()) {
            if (!(element instanceof TypeElement type) || element.getKind() != ElementKind.CLASS) {
                error(element, "Jolt beans must be concrete classes");
                continue;
            }
            if (type.getModifiers().contains(Modifier.ABSTRACT) || !type.getModifiers().contains(Modifier.PUBLIC)) {
                error(type, "Jolt beans must be public, concrete classes");
                continue;
            }
            String name = type.getQualifiedName().toString();
            if (beans.containsKey(name)) {
                error(type, "a class cannot be both @Service and @Controller");
                continue;
            }
            List<String> dependencies = constructorDependencies(type);
            if (dependencies == null) continue;
            List<Route> routes = controller ? routes(type) : List.of();
            beans.put(name, new Bean(type, name, dependencies, routes));
        }
    }

    private List<String> constructorDependencies(TypeElement type) {
        List<ExecutableElement> constructors = type.getEnclosedElements().stream()
                .filter(e -> e.getKind() == ElementKind.CONSTRUCTOR)
                .map(ExecutableElement.class::cast).toList();
        if (constructors.isEmpty()) return List.of(); // implicit public no-arg constructor
        if (constructors.size() != 1) {
            error(type, "Jolt beans must declare exactly one constructor");
            return null;
        }
        ExecutableElement constructor = constructors.getFirst();
        if (!constructor.getModifiers().contains(Modifier.PUBLIC)) {
            error(constructor, "the Jolt bean constructor must be public");
            return null;
        }
        return constructor.getParameters().stream()
                .map(p -> types.erasure(p.asType()).toString()).toList();
    }

    private List<Route> routes(TypeElement controller) {
        TypeMirror request = elements.getTypeElement(HttpRequest.class.getName()).asType();
        TypeMirror response = elements.getTypeElement(HttpResponse.class.getName()).asType();
        List<Route> routes = new ArrayList<>();
        for (Element element : controller.getEnclosedElements()) {
            Get get = element.getAnnotation(Get.class);
            if (get == null) continue;
            if (!(element instanceof ExecutableElement method)
                    || !method.getModifiers().contains(Modifier.PUBLIC)) {
                error(element, "@Get methods must be public");
                continue;
            }
            if (!types.isSameType(method.getReturnType(), response)) {
                error(method, "@Get methods must return HttpResponse");
                continue;
            }
            List<? extends VariableElement> parameters = method.getParameters();
            if (parameters.size() > 1 || (parameters.size() == 1
                    && !types.isSameType(parameters.getFirst().asType(), request))) {
                error(method, "@Get methods accept either no arguments or one HttpRequest");
                continue;
            }
            if (!get.value().startsWith("/")) {
                error(method, "@Get path must start with '/'");
                continue;
            }
            routes.add(new Route(get.value(), method.getSimpleName().toString(), parameters.size() == 1));
        }
        routes.sort(Comparator.comparing(Route::path));
        return List.copyOf(routes);
    }

    private List<Bean> order(Map<String, Bean> beans) {
        List<Bean> result = new ArrayList<>();
        Set<String> done = new HashSet<>();
        while (result.size() < beans.size()) {
            boolean progress = false;
            for (Bean bean : beans.values()) {
                if (done.contains(bean.name())) continue;
                boolean ready = bean.dependencies().stream()
                        .filter(beans::containsKey).allMatch(done::contains);
                if (ready) {
                    result.add(bean);
                    done.add(bean.name());
                    progress = true;
                }
            }
            if (!progress) {
                String cycle = beans.keySet().stream().filter(n -> !done.contains(n)).sorted().toList().toString();
                error(null, "constructor dependency cycle inside module: " + cycle);
                return null;
            }
        }
        return result;
    }

    private void generate(String module, List<Bean> beans) throws IOException {
        String className = module + ".JoltModuleBootstrap";
        JavaFileObject source = filer.createSourceFile(className,
                beans.stream().map(Bean::element).toArray(Element[]::new));
        String model = beans.toString();
        String hash = sha256(model).substring(0, 16);
        Map<String, String> variables = new HashMap<>();

        try (Writer out = source.openWriter()) {
            out.write("package " + module + ";\n\n");
            out.write("@" + Generated.class.getName() + "(\"" + getClass().getName() + "\")\n");
            out.write("public final class JoltModuleBootstrap {\n");
            out.write("  private JoltModuleBootstrap() {}\n");
            out.write("  public static jolt.spi.ModuleBootstrap create() {\n");
            out.write("    return context -> {\n");
            int index = 0;
            for (Bean bean : beans) {
                String variable = "bean" + index++;
                variables.put(bean.name(), variable);
                String args = bean.dependencies().stream()
                        .map(dep -> variables.containsKey(dep) ? variables.get(dep)
                                : "context.require(" + dep + ".class)")
                        .reduce((a, b) -> a + ", " + b).orElse("");
                out.write("      " + bean.name() + " " + variable + " = new " + bean.name()
                        + "(" + args + ");\n");
                out.write("      context.export(" + bean.name() + ".class, " + variable + ");\n");
                for (Route route : bean.routes()) {
                    String handler = route.takesRequest() ? variable + "::" + route.method()
                            : "request -> " + variable + "." + route.method() + "()";
                    out.write("      context.get(\"" + escape(route.path()) + "\", " + handler + ");\n");
                }
            }
            out.write("    };\n  }\n");
            // The model hash deliberately changes the public ABI when wiring changes.
            out.write("  public static void model_" + hash + "() {}\n");
            out.write("}\n");
        }
    }

    private void error(Element element, String message) {
        messages.printMessage(Diagnostic.Kind.ERROR, message, element);
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String sha256(String value) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder();
            for (byte b : bytes) result.append(String.format("%02x", b));
            return result.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private record Bean(TypeElement element, String name, List<String> dependencies, List<Route> routes) {}
    private record Route(String path, String method, boolean takesRequest) {}
}
