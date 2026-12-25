package jolt.release;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import jolt.model.ModuleModel;
import jolt.model.ObjectGraph;
import jolt.source.JavaText;

/** Generates the main class of a release, which creates all objects with direct calls. */
final class ApplicationSource {
    private static final String PACKAGE = "jolt.application";
    static final String NAME = PACKAGE + ".Main";
    /** The directory of the generated sources below that of all. */
    static final Path DIRECTORY = Path.of(PACKAGE.replace('.', '/'));
    /** A method can have at most 64 KB, and each value that it passes takes up to 10 bytes. */
    private static final int VALUES_PER_METHOD = 2_000;

    /** The call that creates an object, without its arguments, and the place of the object in the array of all. */
    private record Factory(String call, int index) {}

    private final ObjectGraph graph;
    private final Map<String, Factory> factories = new HashMap<>();
    private final Map<String, String> sources = new TreeMap<>();
    /** The first part of each main package, which a variable would hide. */
    private final Set<String> packageStarts;
    private final StringBuilder methods = new StringBuilder();
    private final String objects;
    private final String settings;
    private final String created;
    private int lists;

    private ApplicationSource(List<ModuleModel> modules, ObjectGraph graph) {
        this.graph = graph;
        this.packageStarts = modules.stream().map(ApplicationSource::packageStartOf).collect(Collectors.toCollection(HashSet::new));
        this.objects = free("objects");
        this.settings = free("settings");
        this.created = free("created");
        for (ModuleModel module : modules) {
            String bootstrap = isHidden(packageStartOf(module)) ? passOn(module) : module.bootstrap();
            for (int index = 0; index < module.objects().size(); index++)
                factories.put(module.objects().get(index).name(), new Factory(bootstrap + "." + ModuleModel.factoryOf(index), factories.size()));
        }
    }

    /** The sources by the binary names of their classes. The graph has the objects of the modules. */
    static Map<String, String> generate(List<ModuleModel> modules, ObjectGraph graph) {
        ApplicationSource source = new ApplicationSource(modules, graph);
        source.write();
        return source.sources;
    }

    private String free(String name) { return packageStarts.contains(name) ? free(name + "_") : name; }

    private static String packageStartOf(ModuleModel module) { return module.mainPackage().split("\\.", 2)[0]; }

    /** Whether a class hides packages that start with the name: one that Java imports everywhere, or a generated one. */
    private static boolean isHidden(String packageStart) {
        return packageStart.equals("Main") || packageStart.startsWith("Module") || Object.class.getResource(packageStart + ".class") != null;
    }

    /** Adds a class that passes calls to the bootstrap of the module. An import finds the bootstrap even if its package is hidden. */
    private String passOn(ModuleModel module) {
        String name = "Module" + sources.size();
        StringBuilder calls = new StringBuilder();
        for (int index = 0; index < module.objects().size(); index++) {
            String object = module.objects().get(index).name();
            List<String> types = graph.isConfiguration(object) ? List.of("jolt.spi.Settings") : graph.targetsFor(object).stream()
                    .map(targets -> targets.list() ? "java.util.List<?>" : "java.lang.Object").toList();
            String method = ModuleModel.factoryOf(index);
            calls.append("\n    static java.lang.Object ").append(method).append('(').append(IntStream.range(0, types.size())
                            .mapToObj(number -> types.get(number) + " argument" + number).collect(Collectors.joining(", ")))
                    .append(") throws java.lang.Throwable {\n        return ").append(ModuleModel.BOOTSTRAP).append('.').append(method).append('(')
                    .append(IntStream.range(0, types.size()).mapToObj(number -> "argument" + number).collect(Collectors.joining(", ")))
                    .append(");\n    }\n");
        }
        sources.put(PACKAGE + "." + name, "package " + PACKAGE + ";\n\nimport " + module.bootstrap()
                + ";\n\n/** Calls the module " + module.module() + ", whose package a class hides in other sources. */\nfinal class " + name
                + " {" + calls + "}\n");
        return name;
    }

    private void write() {
        List<List<String>> parts = parts(graph.configurations());
        int configurations = parts.size();
        parts.addAll(parts(graph.creationOrder()));
        String all = IntStream.range(0, parts.size()).mapToObj(part ->
                (part == configurations ? "        " + settings + ".failIfInvalid();\n" : "")
                        + "        create" + part + "(" + objects + ", " + settings + ", " + created + ");\n").collect(Collectors.joining());
        if (configurations == parts.size()) all += "        " + settings + ".failIfInvalid();\n";
        for (int part = 0; part < parts.size(); part++) {
            boolean configuration = part < configurations;
            String content = parts.get(part).stream().map(object -> "        " + create(object, configuration) + ";\n").collect(Collectors.joining());
            methods.append("\n    private static void create").append(part).append("(Object[] ").append(objects).append(", jolt.spi.Settings ")
                    .append(settings).append(", jolt.launch.CreatedObjects ").append(created).append(") throws Throwable {\n").append(content)
                    .append("    }\n");
        }
        String arguments = free("arguments");
        sources.put(NAME, """
                package %1$s;

                /** Generated by Jolt. A change here has no effect. */
                public final class Main implements jolt.launch.Application {
                    public static void main(String[] %2$s) { jolt.launch.Launcher.start(new Main()); }

                    @Override
                    public Object[] createObjects(jolt.spi.Settings %3$s, jolt.launch.CreatedObjects %4$s) throws Throwable {
                        Object[] %5$s = new Object[%6$d];
                %7$s        return %5$s;
                    }
                %8$s}
                """.formatted(PACKAGE, arguments, settings, created, objects, factories.size(), all, methods));
    }

    /** Divides objects in their creation order into the content of the methods. */
    private List<List<String>> parts(List<String> names) {
        List<List<String>> parts = new ArrayList<>();
        int values = VALUES_PER_METHOD;
        for (String object : names) {
            if (values >= VALUES_PER_METHOD) {
                parts.add(new ArrayList<>());
                values = 0;
            }
            parts.getLast().add(object);
            values += 2;
            values += graph.targetsFor(object).size();
        }
        return parts;
    }

    /** Only a configuration record needs the settings. The receiver gets all other objects. */
    private String create(String object, boolean configuration) {
        Factory factory = factories.get(object);
        String creation = place(object) + " = " + factory.call() + "(" + (configuration ? settings : graph.targetsFor(object).stream()
                .map(targets -> targets.list() ? list(targets.names()) : place(targets.names().getFirst())).collect(Collectors.joining(", "))) + ")";
        if (configuration) return creation;
        return created + ".add(" + (graph.isResource(object) ? JavaText.literal(object) + ", " : "") + creation + ")";
    }

    private String place(String object) { return objects + "[" + factories.get(object).index() + "]"; }

    /** A call of a method that creates the list. Unlike {@link List#of}, the list answers questions about null. */
    private String list(List<String> elements) {
        String name = "list" + lists++;
        StringBuilder fills = new StringBuilder();
        for (int first = 0; first < elements.size(); first += VALUES_PER_METHOD) {
            fills.append("        ").append(name).append("From").append(first).append("(elements, ").append(objects).append(");\n");
            methods.append("\n    private static void ").append(name).append("From").append(first).append("(Object[] elements, Object[] ")
                    .append(objects).append(") {\n");
            for (int index = first; index < Math.min(first + VALUES_PER_METHOD, elements.size()); index++)
                methods.append("        elements[").append(index).append("] = ").append(place(elements.get(index))).append(";\n");
            methods.append("    }\n");
        }
        methods.append("\n    private static java.util.List<?> ").append(name).append("(Object[] ").append(objects)
                .append(") {\n        Object[] elements = new Object[").append(elements.size()).append("];\n").append(fills)
                .append("        return java.util.Collections.unmodifiableList(java.util.Arrays.asList(elements));\n    }\n");
        return name + "(" + objects + ")";
    }
}
