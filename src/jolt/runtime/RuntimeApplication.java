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
    /** In module order and, within a module, in the order of the declarations. */
    private final SequencedMap<String, RegisteredBean> beans = new LinkedHashMap<>();
    private final List<Context> contexts = new ArrayList<>();
    private final List<BeanDeclaration<?>> declaredBeans = new ArrayList<>();
    private final List<SwitchedValue.Change> preparedChanges = new ArrayList<>();
    private final ObjectVersion version = new ObjectVersion();
    /** The types of all objects except configuration records, once the creation has begun. */
    private List<String> creationOrder = List.of();
    private boolean sealed;

    RuntimeApplication retaining(Set<String> modules) {
        if (!sealed) throw new IllegalStateException("cannot copy an application before it is sealed");
        RuntimeApplication retained = new RuntimeApplication();
        beans.forEach((type, bean) -> {
            if (modules.contains(bean.module())) retained.beans.put(type, bean);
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
        List<String> declared = declaredBeans.stream().skip(previous).map(BeanDeclaration::type).toList();
        List<String> expected = model.objects().stream().map(ObjectModel::type).toList();
        if (!declared.equals(expected))
            throw new IllegalStateException(
                    "module " + model.module() + " declares " + declared + " instead of " + expected);
    }

    /**
     * Creates the declared objects, first the configuration records and then each after its dependencies. If a record is
     * not valid, no other object is created. The graph contains them and the preserved ones, which keep their references to
     * the running application until {@link #replace}.
     */
    void createObjects(ObjectGraph graph, Settings settings) throws Throwable {
        requireMutable();
        creationOrder = graph.creationOrder();
        List<RegisteredBean> preserved = List.copyOf(beans.values());
        Map<String, BeanDeclaration<?>> declarations = new HashMap<>();
        declaredBeans.forEach(bean -> declarations.put(bean.type(), bean));
        for (String type : graph.configurations())
            if (declarations.containsKey(type)) beans.put(type, create(declarations.get(type), graph, settings));
        settings.failIfInvalid();
        for (String type : graph.creationOrder())
            if (declarations.containsKey(type)) beans.put(type, create(declarations.get(type), graph, settings));
        for (String type : graph.types()) beans.putLast(type, beans.get(type));

        for (RegisteredBean bean : preserved) prepareChanges(bean, graph);
        contexts.forEach(Context::detach);
        contexts.clear();
        declaredBeans.clear();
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

    private RegisteredBean create(BeanDeclaration<?> bean, ObjectGraph graph, Settings settings) throws Throwable {
        List<ImplementationReference> references = new ArrayList<>();
        List<ImplementationList<?>> lists = new ArrayList<>();
        Object instance = bean.factory().create(new Dependencies() {
            @Override
            public Settings settings() { return settings; }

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
        return new RegisteredBean(bean.module(), references, lists, instance);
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

    /** The objects that exist, without configuration records, each after those that it needs. */
    List<Object> objectsInCreationOrder() { return objectsWithout(Map.of()); }

    /** The same without the objects that the other application has too. */
    List<Object> objectsWithout(RuntimeApplication other) { return objectsWithout(other.beans); }

    private List<Object> objectsWithout(Map<String, RegisteredBean> others) {
        List<Object> objects = new ArrayList<>();
        for (String type : creationOrder) {
            RegisteredBean bean = beans.get(type);
            // An application takes over the registration of an object that it preserves.
            if (bean != null && bean != others.get(type)) objects.add(bean.instance());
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
        public <T> void declare(Class<T> type, ObjectFactory<T> factory) {
            RuntimeApplication application = application();
            application.requireMutable();
            application.declaredBeans.add(new BeanDeclaration<>(module, type.getName(), factory));
        }
    }

    private record RegisteredBean(String module, List<ImplementationReference> references,
                                  List<ImplementationList<?>> lists, Object instance) {}
    private record BeanDeclaration<T>(String module, String type, ObjectFactory<T> factory) {}
}
