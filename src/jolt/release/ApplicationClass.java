package jolt.release;

import jolt.launch.Application;
import jolt.launch.CreatedObjects;
import jolt.launch.Launcher;
import jolt.model.ModuleModel;
import jolt.model.ObjectGraph;
import jolt.spi.Settings;

import java.lang.classfile.ClassBuilder;
import java.lang.classfile.ClassFile;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.attribute.ExceptionsAttribute;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Generates the main class of a release, which creates all objects with direct calls. A class file names other classes
 * without regard to imports, so a module can have the name of any class.
 */
final class ApplicationClass {
    static final String NAME = "jolt.application.Main";

    private static final ClassDesc MAIN = ClassDesc.of(NAME);
    private static final ClassDesc OBJECTS = ConstantDescs.CD_Object.arrayType();
    private static final ClassDesc SETTINGS = descriptorOf(Settings.class);
    private static final ClassDesc CREATED = descriptorOf(CreatedObjects.class);
    /** Creates a part of the objects, writes them to the array and passes them to the receiver. */
    private static final MethodTypeDesc CREATE =
            MethodTypeDesc.of(ConstantDescs.CD_void, OBJECTS, SETTINGS, CREATED);
    /** A method can have at most 64 KB, and each value that it passes takes up to 10 bytes. */
    private static final int VALUES_PER_METHOD = 2_000;

    /** The generated method that creates an object, and the place of the object in the array of all. */
    private record Factory(ClassDesc bootstrap, String method, int index) {}

    /** The part of a list that one method writes to the array of its elements. */
    private record Chunk(List<String> elements, int first, int end) {}

    private final ObjectGraph graph;
    private final Map<String, Factory> factories = new HashMap<>();
    private final ClassBuilder type;
    /** Each has a method with its index in the name. */
    private final List<Chunk> chunks = new ArrayList<>();

    private ApplicationClass(List<ModuleModel> modules, ObjectGraph graph, ClassBuilder type) {
        this.graph = graph;
        this.type = type;
        for (ModuleModel module : modules)
            for (int index = 0; index < module.objects().size(); index++)
                factories.put(module.objects().get(index).name(), new Factory(
                        ClassDesc.of(ModuleModel.bootstrapOf(module.module())), ModuleModel.factoryOf(index),
                        factories.size()));
    }

    /** The graph has the objects of the modules. */
    static byte[] generate(List<ModuleModel> modules, ObjectGraph graph) {
        return ClassFile.of().build(MAIN, type -> new ApplicationClass(modules, graph, type).write());
    }

    private void write() {
        type.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_FINAL | ClassFile.ACC_SUPER)
                .withInterfaceSymbols(descriptorOf(Application.class))
                .withMethodBody(ConstantDescs.INIT_NAME, ConstantDescs.MTD_void, ClassFile.ACC_PUBLIC, code -> code
                        .aload(0)
                        .invokespecial(ConstantDescs.CD_Object, ConstantDescs.INIT_NAME, ConstantDescs.MTD_void)
                        .return_())
                .withMethodBody("main", MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_String.arrayType()),
                        ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC, code -> code
                                .new_(MAIN).dup()
                                .invokespecial(MAIN, ConstantDescs.INIT_NAME, ConstantDescs.MTD_void)
                                .invokestatic(descriptorOf(Launcher.class), "start",
                                        MethodTypeDesc.of(ConstantDescs.CD_void, descriptorOf(Application.class)))
                                .return_());
        List<List<String>> parts = parts(graph.configurations());
        int configurations = parts.size();
        parts.addAll(parts(graph.creationOrder()));
        for (int part = 0; part < parts.size(); part++) {
            List<String> objects = parts.get(part);
            boolean configuration = part < configurations;
            withStaticMethod("create" + part, CREATE,
                    code -> objects.forEach(object -> create(object, configuration, code)));
        }
        for (int chunk = 0; chunk < chunks.size(); chunk++) {
            Chunk content = chunks.get(chunk);
            withStaticMethod("fill" + chunk, MethodTypeDesc.of(ConstantDescs.CD_void, OBJECTS, OBJECTS),
                    code -> fill(content, code));
        }
        type.withMethod("createObjects", MethodTypeDesc.of(OBJECTS, SETTINGS, CREATED), ClassFile.ACC_PUBLIC, method -> method
                .with(ExceptionsAttribute.ofSymbols(ConstantDescs.CD_Throwable))
                .withCode(code -> {
                    code.loadConstant(factories.size()).anewarray(ConstantDescs.CD_Object).astore(3);
                    for (int part = 0; part < configurations; part++) callPart(part, code);
                    code.aload(1).invokeinterface(SETTINGS, "failIfInvalid", ConstantDescs.MTD_void);
                    for (int part = configurations; part < parts.size(); part++) callPart(part, code);
                    code.aload(3).areturn();
                }));
    }

    /** Local variable 1 has the settings, 2 the receiver, and 3 the array of all objects. */
    private static void callPart(int part, CodeBuilder code) {
        code.aload(3).aload(1).aload(2).invokestatic(MAIN, "create" + part, CREATE);
    }

    /** Divides objects in their creation order into the content of the methods. */
    private List<List<String>> parts(List<String> objects) {
        List<List<String>> parts = new ArrayList<>();
        int values = VALUES_PER_METHOD;
        for (String object : objects) {
            if (values >= VALUES_PER_METHOD) {
                parts.add(new ArrayList<>());
                values = 0;
            }
            parts.getLast().add(object);
            values += 2;
            for (ObjectGraph.Targets targets : graph.targetsFor(object))
                values += targets.list() ? 3 + Math.ceilDiv(targets.names().size(), VALUES_PER_METHOD) : 1;
        }
        return parts;
    }

    /**
     * Local variable 0 has the array of all objects, 1 the settings, which only a configuration record needs, and 2 the
     * receiver, which gets all other objects.
     */
    private void create(String object, boolean configuration, CodeBuilder code) {
        Factory factory = factories.get(object);
        List<ClassDesc> parameters = new ArrayList<>();
        code.aload(0).loadConstant(factory.index());
        if (configuration) {
            parameters.add(SETTINGS);
            code.aload(1);
        }
        for (ObjectGraph.Targets targets : graph.targetsFor(object)) {
            parameters.add(targets.list() ? ConstantDescs.CD_List : ConstantDescs.CD_Object);
            if (targets.list()) loadList(targets.names(), code);
            else code.aload(0).loadConstant(indexOf(targets.names().getFirst())).aaload();
        }
        code.invokestatic(factory.bootstrap(), factory.method(),
                MethodTypeDesc.of(ConstantDescs.CD_Object, parameters));
        if (!configuration) code.dup_x2();
        code.aastore();
        if (configuration) return;
        code.aload(2).swap();
        if (graph.isResource(object))
            code.loadConstant(object).swap().invokeinterface(CREATED, "add",
                    MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_String, ConstantDescs.CD_Object));
        else code.invokeinterface(CREATED, "add", MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_Object));
    }

    /** Unlike {@link List#of}, the list answers questions about null. */
    private void loadList(List<String> elements, CodeBuilder code) {
        code.loadConstant(elements.size()).anewarray(ConstantDescs.CD_Object);
        for (int first = 0; first < elements.size(); first += VALUES_PER_METHOD) {
            code.dup().aload(0).invokestatic(MAIN, "fill" + chunks.size(),
                    MethodTypeDesc.of(ConstantDescs.CD_void, OBJECTS, OBJECTS));
            chunks.add(new Chunk(elements, first, Math.min(first + VALUES_PER_METHOD, elements.size())));
        }
        code.invokestatic(descriptorOf(Arrays.class), "asList", MethodTypeDesc.of(ConstantDescs.CD_List, OBJECTS))
                .invokestatic(descriptorOf(Collections.class), "unmodifiableList",
                        MethodTypeDesc.of(ConstantDescs.CD_List, ConstantDescs.CD_List));
    }

    /** Local variable 0 has the array of the elements, and 1 that of all objects. */
    private void fill(Chunk chunk, CodeBuilder code) {
        for (int index = chunk.first(); index < chunk.end(); index++)
            code.aload(0).loadConstant(index)
                    .aload(1).loadConstant(indexOf(chunk.elements().get(index))).aaload().aastore();
    }

    private int indexOf(String object) { return factories.get(object).index(); }

    private void withStaticMethod(String name, MethodTypeDesc descriptor, Consumer<CodeBuilder> content) {
        type.withMethodBody(name, descriptor, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
            content.accept(code);
            code.return_();
        });
    }

    private static ClassDesc descriptorOf(Class<?> type) { return type.describeConstable().orElseThrow(); }
}
