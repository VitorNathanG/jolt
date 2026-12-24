package jolt.runtime;

import jolt.spi.ApplicationObjects;
import jolt.spi.Dependencies;
import jolt.spi.Dependency;
import jolt.spi.ModuleBootstrap;
import jolt.spi.ModuleContext;
import jolt.spi.ObjectFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SequencedMap;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

/** Creates and owns the objects that generated code declares. */
final class RuntimeApplication implements ApplicationObjects {
    /** In module order and, within a module, in the order of the declarations. */
    private final SequencedMap<String, RegisteredBean> beans = new LinkedHashMap<>();
    private final List<Context> contexts = new ArrayList<>();
    private final List<BeanDeclaration<?>> declaredBeans = new ArrayList<>();
    private final List<Runnable> referenceSwitches = new ArrayList<>();
    private boolean sealed;

    RuntimeApplication retaining(Set<String> modules) {
        if (!sealed) throw new IllegalStateException("cannot copy an application before it is sealed");
        RuntimeApplication retained = new RuntimeApplication();
        beans.forEach((type, bean) -> {
            if (modules.contains(bean.module())) retained.beans.put(type, bean);
        });
        return retained;
    }

    /** Collects the declarations of a module without creating objects. */
    void declare(String module, ModuleBootstrap bootstrap) {
        requireMutable();
        Context context = new Context(this, module);
        contexts.add(context);
        bootstrap.initialize(context);
    }

    /**
     * For each module with direct parameters, the modules whose objects they receive. Creates no objects, and fails if a
     * dependency cannot be satisfied.
     */
    Map<String, Set<String>> directDependencies(List<String> moduleOrder) {
        Map<String, String> owners = new HashMap<>();
        moduleOrder.forEach(module -> nodesOf(module).forEach(node -> owners.put(node.type(), module)));
        List<ObjectGraph.Node> listed = moduleOrder.stream().flatMap(this::nodesOf).toList();
        ObjectGraph graph = new ObjectGraph(listed);
        Map<String, Set<String>> direct = new HashMap<>();
        for (ObjectGraph.Node node : listed)
            for (Dependency dependency : node.dependencies())
                if (dependency instanceof Dependency.OnDirect(String type))
                    direct.computeIfAbsent(owners.get(node.type()), ignored -> new HashSet<>())
                            .add(owners.get(graph.implementationOf(type)));
        return direct;
    }

    /**
     * Creates the declared objects, each after its dependencies. The preserved objects keep their references to the
     * running application until {@link #switchReferences}.
     */
    void createObjects(List<String> moduleOrder) throws Throwable {
        requireMutable();
        List<ObjectGraph.Node> listed = moduleOrder.stream().flatMap(this::nodesOf).toList();
        // Constructors can change objects of the running application, so wiring errors are found before any of them runs.
        ObjectGraph graph = new ObjectGraph(listed);

        List<RegisteredBean> preserved = List.copyOf(beans.values());
        Map<String, BeanDeclaration<?>> declarations = new HashMap<>();
        declaredBeans.forEach(bean -> declarations.put(bean.node().type(), bean));
        for (String type : graph.creationOrder())
            if (declarations.containsKey(type)) beans.put(type, create(declarations.get(type), graph));
        for (ObjectGraph.Node node : listed) beans.putLast(node.type(), beans.get(node.type()));

        for (RegisteredBean bean : preserved) prepareSwitches(bean, graph);
        contexts.forEach(Context::detach);
        contexts.clear();
        declaredBeans.clear();
    }

    /** Makes the preserved objects use this application. It cannot fail, so that it can be part of the publication. */
    void switchReferences() {
        referenceSwitches.forEach(Runnable::run);
    }

    private void prepareSwitches(RegisteredBean bean, ObjectGraph graph) {
        for (ImplementationReference reference : bean.references()) {
            Object implementation = implementationOf(reference.type(), graph);
            referenceSwitches.add(() -> reference.switchTo(implementation));
        }
        for (ImplementationList<?> list : bean.lists())
            referenceSwitches.add(list.prepareSwitch(implementationsOf(list.type(), graph)));
    }

    private Stream<ObjectGraph.Node> nodesOf(String module) {
        return Stream.concat(
                beans.values().stream().filter(bean -> bean.module().equals(module)).map(RegisteredBean::node),
                declaredBeans.stream().filter(bean -> bean.module().equals(module)).map(BeanDeclaration::node));
    }

    private RegisteredBean create(BeanDeclaration<?> bean, ObjectGraph graph) throws Throwable {
        List<ImplementationReference> references = new ArrayList<>();
        List<ImplementationList<?>> lists = new ArrayList<>();
        Object instance = bean.factory().create(new Dependencies() {
            @Override
            public <T> T require(Class<T> type) { return beanOf(type); }

            @Override
            @SuppressWarnings("unchecked")
            public <T> Supplier<T> reference(String type) {
                ImplementationReference reference =
                        new ImplementationReference(type, implementationOf(type, graph));
                references.add(reference);
                return (Supplier<T>) reference;
            }

            @Override
            @SuppressWarnings("unchecked")
            public <T> T implementation(String type) { return (T) implementationOf(type, graph); }

            @Override
            public <T> List<T> references(String type, Function<Supplier<T>, T> factory) {
                ImplementationList<T> list = new ImplementationList<>(type, factory, implementationsOf(type, graph));
                lists.add(list);
                return list;
            }
        });
        return new RegisteredBean(bean.module(), bean.node(), references, lists, instance);
    }

    private Object implementationOf(String type, ObjectGraph graph) {
        return beans.get(graph.implementationOf(type)).instance();
    }

    private List<Object> implementationsOf(String type, ObjectGraph graph) {
        return graph.implementationsOf(type).stream().map(name -> beans.get(name).instance()).toList();
    }

    private <T> T beanOf(Class<T> type) {
        RegisteredBean bean = beans.get(type.getName());
        if (bean == null) throw new IllegalStateException("undeclared dependency " + type.getName());
        return type.cast(bean.instance());
    }

    @Override
    public <T> List<T> implementing(Class<T> type) {
        if (!declaredBeans.isEmpty()) throw new IllegalStateException("the objects are not created yet");
        return beans.values().stream().map(RegisteredBean::instance).filter(type::isInstance).map(type::cast).toList();
    }

    void seal() { sealed = true; }

    private void requireMutable() {
        if (sealed) throw new IllegalStateException("application is already sealed");
    }

    private static final class Context implements ModuleContext {
        private RuntimeApplication application;
        private final String module;

        private Context(RuntimeApplication application, String module) {
            this.application = application;
            this.module = module;
        }

        private RuntimeApplication application() {
            if (application == null)
                throw new IllegalStateException("module context is no longer available after bootstrap");
            return application;
        }

        private void detach() { application = null; }

        @Override
        public <T> void declare(Class<?> origin, Class<T> type, List<String> interfaces,
                                List<Dependency> dependencies, ObjectFactory<T> factory) {
            RuntimeApplication application = application();
            application.requireMutable();
            application.declaredBeans.add(new BeanDeclaration<>(module,
                    new ObjectGraph.Node(type.getName(), origin.getName(), interfaces, dependencies), factory));
        }
    }

    private record RegisteredBean(String module, ObjectGraph.Node node, List<ImplementationReference> references,
                                  List<ImplementationList<?>> lists, Object instance) {}
    private record BeanDeclaration<T>(String module, ObjectGraph.Node node, ObjectFactory<T> factory) {}
}
