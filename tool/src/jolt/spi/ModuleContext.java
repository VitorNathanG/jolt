package jolt.spi;

/** Typed link between generated module wiring and the stable runtime. */
public interface ModuleContext {
    <T> T require(Class<T> type);
    <T> T export(Class<T> type, T instance);
    void get(String path, HttpHandler handler);
}
