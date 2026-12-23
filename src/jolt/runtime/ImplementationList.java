package jolt.runtime;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.ListIterator;
import java.util.Spliterator;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * References to all implementations of an interface for one constructor parameter. A reload replaces the whole version,
 * and every call uses only one, so what an earlier call returned keeps its elements.
 */
final class ImplementationList<E> extends AbstractList<E> {
    private final String type;
    private final Function<Supplier<E>, E> factory;
    /** Threads of the application read it while a reload changes it. */
    private volatile Version<E> version;

    ImplementationList(String type, Function<Supplier<E>, E> factory, List<Object> implementations) {
        this.type = type;
        this.factory = factory;
        version = new Version<>(implementations.stream().map(this::newElement).toList());
    }

    /** Name of the interface. */
    String type() { return type; }

    /**
     * Prepares the change to other implementations. Running the result makes the change and cannot fail. A class that was
     * already in the list, by its name, keeps its element.
     */
    Runnable prepareSwitch(List<Object> implementations) {
        List<Runnable> changes = new ArrayList<>();
        List<Element<E>> elements = new ArrayList<>();
        for (Object implementation : implementations) {
            Element<E> element = version.elementFor(implementation.getClass().getName());
            if (element == null) {
                element = newElement(implementation);
            } else {
                ImplementationReference reference = element.reference();
                changes.add(() -> reference.switchTo(implementation));
            }
            elements.add(element);
        }
        Version<E> next = new Version<>(elements);
        changes.add(() -> version = next);
        return () -> changes.forEach(Runnable::run);
    }

    @SuppressWarnings("unchecked")
    private Element<E> newElement(Object implementation) {
        ImplementationReference reference = new ImplementationReference(type, implementation);
        return new Element<>(implementation.getClass().getName(), reference, factory.apply((Supplier<E>) reference));
    }

    @Override public E get(int index) { return version.values().get(index); }
    @Override public int size() { return version.values().size(); }
    @Override public E getFirst() { return version.values().getFirst(); }
    @Override public E getLast() { return version.values().getLast(); }
    @Override public int lastIndexOf(Object element) { return version.values().lastIndexOf(element); }
    @Override public boolean containsAll(Collection<?> others) { return version.values().containsAll(others); }
    @Override public void sort(Comparator<? super E> order) { version.values().sort(order); }
    @Override public void clear() { version.values().clear(); }
    @Override public Object[] toArray() { return version.values().toArray(); }
    @Override public <T> T[] toArray(T[] array) { return version.values().toArray(array); }
    @Override public Iterator<E> iterator() { return version.values().iterator(); }
    @Override public ListIterator<E> listIterator(int index) { return version.values().listIterator(index); }
    @Override public Spliterator<E> spliterator() { return version.values().spliterator(); }
    @Override public List<E> subList(int from, int to) { return version.values().subList(from, to); }
    @Override public List<E> reversed() { return version.values().reversed(); }

    private record Element<E>(String implementationName, ImplementationReference reference, E value) {}

    private record Version<E>(List<Element<E>> elements, List<E> values) {
        Version(List<Element<E>> elements) { this(elements, elements.stream().map(Element::value).toList()); }

        Element<E> elementFor(String implementationName) {
            for (Element<E> element : elements)
                if (element.implementationName().equals(implementationName)) return element;
            return null;
        }
    }
}
