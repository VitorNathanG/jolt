package jolt.test;

import java.util.List;

/**
 * The tests that were asked for. Each name is that of a module, or continues after a slash with the name of a class and of a
 * method, such as {@code web/CartTest.isEmpty}. Without a name, all tests are selected.
 */
public record Selection(List<String> names) {
    public Selection { names = List.copyOf(names); }

    /** Those of the names that are about a module. */
    public Selection in(String module) {
        return new Selection(names.stream().filter(name -> name.equals(module) || name.startsWith(module + "/"))
                .map(name -> name.equals(module) ? "" : name.substring(module.length() + 1)).toList());
    }

    public boolean isEmpty() { return names.isEmpty(); }

    /** Whether a selection in one module has a test. The empty name stands for the module. */
    public boolean has(String type, String method) {
        String test = type + "." + method;
        return names.isEmpty() || names.stream().anyMatch(name -> name.isEmpty() || test.equals(name) || test.startsWith(name + "."));
    }

    /** Whether a selection in one module has everything in it. */
    public boolean isComplete() { return names.isEmpty() || names.contains(""); }
}
