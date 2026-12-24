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
 * References to all implementations of an interface for one constructor parameter. A reload replaces all
 * elements at once, and every call uses only those of one version, so what an earlier call returned keeps its elements.
 */
final class ImplementationList<E> extends AbstractList<E> {
    private final String type;
    private final Function<Supplier<E>, E> factory;
    private final SwitchedValue<Elements<E>> elements;

    ImplementationList(String type, Function<Supplier<E>, E> factory, List<Object> implementations) {
        this.type = type;
        this.factory = factory;
        elements = new SwitchedValue<>(new Elements<>(implementations.stream().map(this::newElement).toList()));
    }

    /** Name of the interface. */
    String type() { return type; }

    /**
     * Prepares the change to other implementations. A class that was already in the list, by its name, keeps its element.
     */
    List<SwitchedValue.Change> changeTo(List<Object> implementations) {
        List<SwitchedValue.Change> changes = new ArrayList<>();
        List<Element<E>> next = new ArrayList<>();
        for (Object implementation : implementations) {
            Element<E> element = elements.newest().elementFor(implementation.getClass().getName());
            if (element == null) element = newElement(implementation);
            else changes.add(element.reference().changeTo(implementation));
            next.add(element);
        }
        changes.add(elements.changeTo(new Elements<>(next)));
        return changes;
    }

    @SuppressWarnings("unchecked")
    private Element<E> newElement(Object implementation) {
        ImplementationReference reference = new ImplementationReference(type, implementation);
        return new Element<>(implementation.getClass().getName(), reference, factory.apply((Supplier<E>) reference));
    }

    private List<E> values() { return elements.get().values(); }

    @Override public E get(int index) { return values().get(index); }
    @Override public int size() { return values().size(); }
    @Override public E getFirst() { return values().getFirst(); }
    @Override public E getLast() { return values().getLast(); }
    @Override public int lastIndexOf(Object element) { return values().lastIndexOf(element); }
    @Override public boolean containsAll(Collection<?> others) { return values().containsAll(others); }
    @Override public void sort(Comparator<? super E> order) { values().sort(order); }
    @Override public void clear() { values().clear(); }
    @Override public Object[] toArray() { return values().toArray(); }
    @Override public <T> T[] toArray(T[] array) { return values().toArray(array); }
    @Override public Iterator<E> iterator() { return values().iterator(); }
    @Override public ListIterator<E> listIterator(int index) { return values().listIterator(index); }
    @Override public Spliterator<E> spliterator() { return values().spliterator(); }
    @Override public List<E> subList(int from, int to) { return values().subList(from, to); }
    @Override public List<E> reversed() { return values().reversed(); }

    private record Element<E>(String implementationName, ImplementationReference reference, E value) {}

    private record Elements<E>(List<Element<E>> elements, List<E> values) {
        Elements(List<Element<E>> elements) { this(elements, elements.stream().map(Element::value).toList()); }

        Element<E> elementFor(String implementationName) {
            for (Element<E> element : elements)
                if (element.implementationName().equals(implementationName)) return element;
            return null;
        }
    }
}
