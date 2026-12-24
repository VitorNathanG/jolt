package jolt.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

class ObjectVersionTest {
    /** Otherwise a request could read a changed value before its version has the previous one. */
    @Test
    void versionHasThePreviousValuesBeforeTheFirstChange() {
        ObjectVersion version = new ObjectVersion();
        ImplementationReference reference = new ImplementationReference("Port", "old");
        ImplementationList<String> list = new ImplementationList<>("Port", Supplier::get, new TreeMap<>(Map.of("Old", "old")));
        SwitchedValue.Change ofReference = reference.changeTo("new");
        SwitchedValue.Change ofList = list.changeTo(new TreeMap<>()).getLast();

        version.retire(List.of(
                new SwitchedValue.Change(ofReference.value(), () -> {
                    ofReference.action().run();
                    assertEquals("new", reference.get());
                    assertEquals("old", version.call(reference::get));
                }),
                new SwitchedValue.Change(ofList.value(), () -> {
                    ofList.action().run();
                    assertEquals(0, list.size());
                    assertEquals(1, version.call(list::size));
                })));

        assertEquals("new", reference.get());
        assertEquals(0, list.size());
    }
}
