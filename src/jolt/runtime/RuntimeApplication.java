package jolt.runtime;

import jolt.model.ModuleModel;
import jolt.model.ObjectGraph;
import jolt.model.ObjectModel;
import jolt.spi.ApplicationObjects;
import jolt.spi.Dependencies;
import jolt.spi.ModuleBootstrap;
import jolt.spi.ModuleContext;
import jolt.spi.ObjectFactory;
import jolt.spi.Settings;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SequencedMap;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/** Creates and owns the objects that generated code declares. */
final class RuntimeApplication implements ApplicationObjects {
    /** By name, in module order and, within a module, in the order of the declarations. */
    private final SequencedMap<String, RegisteredBean> beans = new LinkedHashMap<>();
    private final List<Context> contexts = new ArrayList<>();
    private final List<BeanDeclaration> declaredBeans = new ArrayList<>();
    private final List<SwitchedValue.Change> preparedChanges = new ArrayList<>();
    private final ObjectVersion version = new ObjectVersion();
    /** The resources of the running application by their names, until the objects are created. */
    private final Map<String, Object> runningResources = new LinkedHashMap<>();
    /** The names of all objects except configuration records, once the creation has begun. */
    private List<String> creationOrder = List.of();
    private boolean sealed;

    /** A new application with the objects of the given modules, and the given resources of any module. */
    RuntimeApplication retaining(Set<String> modules, Set<String> resources) {
        if (!sealed) throw new IllegalStateException("cannot copy an application before it is sealed");
        RuntimeApplication retained = new RuntimeApplication();
        beans.forEach((name, bean) -> {
            if (bean.resource()) retained.runningResources.put(name, bean.instance());
            if (bean.resource() ? resources.contains(name) : modules.contains(bean.module())) retained.beans.put(name, bean);
        });
        return retained;
    }

    /** Collects the declarations of a module, which are those of its model, without creating objects. */
    void declare(ModuleModel model, ModuleBootstrap bootstrap) {
        requireMutable();
        Context context = new Context(this, model.module());
        contexts.add(context);
        int previous = declaredBeans.size();
        bootstrap.initialize(context);
        List<String> declared = declaredBeans.stream().skip(previous).map(BeanDeclaration::name).toList();
        List<String> expected = model.objects().stream().map(ObjectModel::name).toList();
        if (!declared.equals(expected))
            throw new IllegalStateException(
                    "module " + model.module() + " declares " + declared + " instead of " + expected);
    }

    /**
     * Creates the declared objects except preserved resources, first the configuration records and then each after its
     * dependencies. If a record is not valid, no other object is created. The graph contains them and the preserved ones,
     * which keep their references to the running application until {@link #replace}.
     */
    void createObjects(ObjectGraph graph, Settings settings) throws Throwable {
        requireMutable();
        creationOrder = graph.creationOrder();
        List<RegisteredBean> preserved = List.copyOf(beans.values());
        Map<String, BeanDeclaration> declarations = new HashMap<>();
        for (BeanDeclaration bean : declaredBeans)
            if (!beans.containsKey(bean.name())) declarations.put(bean.name(), bean);
        for (String name : graph.configurations())
            if (declarations.containsKey(name)) beans.put(name, create(declarations.get(name), graph, settings));
        settings.failIfInvalid();
        for (String name : graph.creationOrder()) {
            if (!declarations.containsKey(name)) continue;
            RegisteredBean bean = create(declarations.get(name), graph, settings);
            if (bean.resource()) addResource(name, bean);
            else beans.put(name, bean);
        }
        for (String name : graph.names()) beans.putLast(name, beans.get(name));

        for (RegisteredBean bean : preserved) prepareChanges(bean, graph);
        contexts.forEach(Context::detach);
        contexts.clear();
        declaredBeans.clear();
        runningResources.clear();
    }

    /** Rejects an object that would be closed while another resource uses it, or that keeps the classloader of a module. */
    private void addResource(String name, RegisteredBean bean) {
        Object instance = bean.instance();
        if (instance instanceof AutoCloseable) {
            runningResources.forEach((other, existing) -> requireDistinct(other, existing, name, instance));
            beans.forEach((other, existing) -> {
                if (existing.resource()) requireDistinct(other, existing.instance(), name, instance);
            });
        }
        beans.put(name, bean);
        if (instance.getClass().getClassLoader() instanceof ModuleLoader)
            throw new IllegalStateException("the resource " + name + " has the application class "
                    + instance.getClass().getName() + "; return an object of a class of the JDK or a library, or a"
                    + " jolt.cache.Cache");
    }

    private static void requireDistinct(String name, Object existing, String added, Object instance) {
        if (existing == instance)
            throw new IllegalStateException("the resources " + name + " and " + added + " are the same object, which Jolt would"
                    + " close twice; a @Provides method must open a new one at each call");
    }

    /**
     * Makes the preserved objects use this application, except in requests that started in the previous one. Nothing here
     * refers to the previous one afterwards.
     */
    void replace(RuntimeApplication previous) {
        previous.version.retire(preparedChanges);
        preparedChanges.clear();
    }

    /** Calls the action, in which references lead to the implementations of this application. */
    <R, X extends Throwable> R call(ScopedValue.CallableOp<? extends R, X> action) throws X { return version.call(action); }

    private void prepareChanges(RegisteredBean bean, ObjectGraph graph) {
        for (ImplementationReference reference : bean.references())
            preparedChanges.add(reference.changeTo(implementationOf(reference.type(), graph)));
        for (ImplementationList<?> list : bean.lists())
            preparedChanges.addAll(list.changeTo(implementationsOf(list.type(), graph)));
    }

    private RegisteredBean create(BeanDeclaration bean, ObjectGraph graph, Settings settings) throws Throwable {
        List<ImplementationReference> references = new ArrayList<>();
        List<ImplementationList<?>> lists = new ArrayList<>();
        Object instance = bean.factory().create(new Dependencies() {
            @Override
            public Settings settings() { return settings; }

            @Override
            public <T> T require(Class<T> type) {
                return type.cast(beans.get(graph.objectOf(type.getName())).instance());
            }

            @Override
            @SuppressWarnings("unchecked")
            public <T> T resource(String type) { return (T) beans.get(graph.objectOf(type)).instance(); }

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
        return new RegisteredBean(bean.module(), graph.isResource(bean.name()), references, lists, instance);
    }

    private Object implementationOf(String type, ObjectGraph graph) {
        return beans.get(graph.implementationOf(type)).instance();
    }

    private SequencedMap<String, Object> implementationsOf(String type, ObjectGraph graph) {
        SequencedMap<String, Object> implementations = new LinkedHashMap<>();
        graph.implementationsOf(type).forEach(name -> implementations.put(name, beans.get(name).instance()));
        return implementations;
    }

    @Override
    public <T> List<T> implementing(Class<T> type) {
        if (!declaredBeans.isEmpty()) throw new IllegalStateException("the objects are not created yet");
        return beans.values().stream().map(RegisteredBean::instance).filter(type::isInstance).map(type::cast).toList();
    }

    /** The objects that exist by their names, without configuration records, each after those that it needs. */
    SequencedMap<String, Object> objectsInCreationOrder() { return objectsWithout(Map.of()); }

    /** The same without the objects that the other application has too. */
    SequencedMap<String, Object> objectsWithout(RuntimeApplication other) { return objectsWithout(other.beans); }

    private SequencedMap<String, Object> objectsWithout(Map<String, RegisteredBean> others) {
        SequencedMap<String, Object> objects = new LinkedHashMap<>();
        for (String name : creationOrder) {
            RegisteredBean bean = beans.get(name);
            // An application takes over the registration of an object that it preserves.
            if (bean != null && bean != others.get(name)) objects.put(name, bean.instance());
        }
        return objects;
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
        public void declare(String name, ObjectFactory factory) {
            RuntimeApplication application = application();
            application.requireMutable();
            application.declaredBeans.add(new BeanDeclaration(module, name, factory));
        }
    }

    private record RegisteredBean(String module, boolean resource, List<ImplementationReference> references,
                                  List<ImplementationList<?>> lists, Object instance) {}
    private record BeanDeclaration(String module, String name, ObjectFactory factory) {}
}
