package jolt.release;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.classfile.ClassFile;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.IntStream;
import java.util.stream.Stream;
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

/** Public, because a generated class in another package calls it. */
public class ApplicationClassTest {
    private static final int OBJECTS = 10_001;
    private static final int LIST_OWNER = 0;
    private static final String TASK = "Task";

    /** What a generated method received. Each object is the record of its creation. */
    public record Created(int index, List<Object> arguments) {}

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
        List<ObjectModel> objects = IntStream.range(0, OBJECTS).mapToObj(ApplicationClassTest::object).toList();
        List<ModuleModel> modules = List.of(new ModuleModel("many", objects));
        ObjectGraph graph = new ObjectGraph(modules);
        CREATED.clear();
        List<Object> passedOn = new ArrayList<>();

        Object[] created = load(ApplicationClass.generate(modules, graph)).createObjects(NO_SETTINGS, new CreatedObjects() {
            @Override public void add(Object object) { passedOn.add(object); }
            @Override public void add(String name, Object resource) { throw new AssertionError("no object is a resource"); }
        });

        assertEquals(graph.creationOrder(), CREATED.stream().map(ApplicationClassTest::name).toList());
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

    private static Application load(byte[] main) throws ReflectiveOperationException {
        Map<String, byte[]> classes = Map.of(ApplicationClass.NAME, main, ModuleModel.bootstrapOf("many"), bootstrap());
        ClassLoader loader = new ClassLoader(ApplicationClassTest.class.getClassLoader()) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                byte[] content = classes.get(name);
                if (content == null) throw new ClassNotFoundException(name);
                return defineClass(name, content, 0, content.length);
            }
        };
        return (Application) loader.loadClass(ApplicationClass.NAME).getConstructor().newInstance();
    }

    /** A class with the methods that would be generated, which pass their arguments on. */
    private static byte[] bootstrap() {
        ClassDesc test = ApplicationClassTest.class.describeConstable().orElseThrow();
        ClassDesc array = ConstantDescs.CD_Object.arrayType();
        return ClassFile.of().build(ClassDesc.of(ModuleModel.bootstrapOf("many")), type -> {
            type.withFlags(ClassFile.ACC_PUBLIC);
            for (int index = 0; index < OBJECTS; index++) {
                int object = index;
                List<ClassDesc> parameters = object == LIST_OWNER ? List.of(ConstantDescs.CD_List)
                        : Collections.nCopies(object % 2 == 1 ? 1 : 0, ConstantDescs.CD_Object);
                type.withMethodBody(ModuleModel.factoryOf(object),
                        MethodTypeDesc.of(ConstantDescs.CD_Object, parameters),
                        ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC, code -> {
                            code.loadConstant(object)
                                    .loadConstant(parameters.size()).anewarray(ConstantDescs.CD_Object);
                            if (!parameters.isEmpty()) code.dup().iconst_0().aload(0).aastore();
                            code.invokestatic(test, "create",
                                    MethodTypeDesc.of(ConstantDescs.CD_Object, ConstantDescs.CD_int, array)).areturn();
                        });
            }
        });
    }
}
