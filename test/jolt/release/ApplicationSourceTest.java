package jolt.release;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import jolt.compile.GeneratedCompiler;
import jolt.launch.Application;
import jolt.launch.CreatedObjects;
import jolt.model.Dependency;
import jolt.model.ModuleModel;
import jolt.model.ObjectGraph;
import jolt.model.ObjectModel;
import jolt.model.Position;
import jolt.spi.Setting;
import jolt.spi.Settings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Public, because a generated class in another package calls it. */
public class ApplicationSourceTest {
    private static final int OBJECTS = 10_001;
    private static final int LIST_OWNER = 0;
    private static final String TASK = "Task";

    /** What a generated method received. Each object is the record of its creation. */
    public record Created(int index, List<Object> arguments) {}

    @TempDir
    private Path directory;

    private static final List<Integer> CREATED = new ArrayList<>();
    private static final Settings NO_SETTINGS = new Settings() {
        @Override
        public Object create(String prefix, String type, Setting[] settings, Function<Object[], Object> constructor) {
            throw new AssertionError("no object has settings");
        }

        @Override public void failIfInvalid() {}
    };

    /** Called by the bootstrap of the test. */
    public static Object create(int index, Object[] arguments) {
        CREATED.add(index);
        return new Created(index, Arrays.asList(arguments));
    }

    /**
     * The first object needs a list of all others, and each with an odd index the next one. So the order of
     * creation differs from that of the model, and neither the objects nor the list fit into one method.
     */
    @Test
    void largeApplicationIsCreatedInSeveralMethods() throws Throwable {
        List<ObjectModel> objects = IntStream.range(0, OBJECTS).mapToObj(ApplicationSourceTest::object).toList();
        List<ModuleModel> modules = List.of(new ModuleModel("many", "many", objects));
        ObjectGraph graph = new ObjectGraph(modules);
        CREATED.clear();
        List<Object> passedOn = new ArrayList<>();

        Object[] created = load(ApplicationSource.generate(modules, graph)).createObjects(NO_SETTINGS, new CreatedObjects() {
            @Override public void add(Object object) { passedOn.add(object); }
            @Override public void add(String name, Object resource) { throw new AssertionError("no object is a resource"); }
        });

        assertEquals(graph.creationOrder(), CREATED.stream().map(ApplicationSourceTest::name).toList());
        assertEquals(CREATED, passedOn.stream().map(object -> ((Created) object).index()).toList());
        assertEquals(IntStream.range(0, OBJECTS).boxed().toList(),
                Stream.of(created).map(object -> ((Created) object).index()).toList());
        List<Integer> others = IntStream.range(LIST_OWNER + 1, OBJECTS).boxed().toList();
        for (Object object : created) {
            Created creation = (Created) object;
            if (creation.index() == LIST_OWNER) {
                List<?> list = (List<?>) creation.arguments().getFirst();
                assertEquals(others, list.stream().map(element -> ((Created) element).index()).toList());
                assertEquals(1, creation.arguments().size());
            } else {
                assertEquals(creation.index() % 2 == 1 ? List.of(created[creation.index() + 1]) : List.of(),
                        creation.arguments());
            }
        }
    }

    private static ObjectModel object(int index) {
        Position position = new Position("Many.java", 1, "", 0);
        List<Dependency> dependencies = index == LIST_OWNER ? List.of(new Dependency(Dependency.Kind.ALL, TASK, position))
                : index % 2 == 1 ? List.of(new Dependency(Dependency.Kind.CLASS, name(index + 1), position)) : List.of();
        return new ObjectModel(name(index), name(index),
                index == LIST_OWNER ? List.of() : List.of(TASK), new ObjectModel.Component(dependencies));
    }

    /** Sorted by name as by index. */
    private static String name(int index) { return "many.Object%05d".formatted(index); }

    private Application load(Map<String, String> main) throws Exception {
        Map<String, String> sources = new HashMap<>(main);
        sources.put(ModuleModel.bootstrapIn("many"), bootstrap());
        Path framework = Path.of(ApplicationSource.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path tests = Path.of(ApplicationSourceTest.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        assertEquals(List.of(), new GeneratedCompiler(framework, List.of()).compile("many", sources, directory, List.of(tests)));
        // The classes are loaded once and stay in use after this method.
        @SuppressWarnings("resource")
        ClassLoader loader = new URLClassLoader(new URL[] {directory.toUri().toURL()}, ApplicationSourceTest.class.getClassLoader());
        return (Application) loader.loadClass(ApplicationSource.NAME).getConstructor().newInstance();
    }

    /** A class with the methods that would be generated, which pass their arguments on. */
    private static String bootstrap() {
        StringBuilder source = new StringBuilder("package many;\npublic class JoltModuleBootstrap {\n");
        for (int index = 0; index < OBJECTS; index++) {
            boolean hasArgument = index == LIST_OWNER || index % 2 == 1;
            source.append("    public static Object ").append(ModuleModel.factoryOf(index)).append('(')
                    .append(index == LIST_OWNER ? "java.util.List<?> argument" : hasArgument ? "Object argument" : "")
                    .append(") { return jolt.release.ApplicationSourceTest.create(").append(index).append(", new Object[] {")
                    .append(hasArgument ? "argument" : "").append("}); }\n");
        }
        return source.append("}\n").toString();
    }
}
