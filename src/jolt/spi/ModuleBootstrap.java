package jolt.spi;

/** Fixed contract implemented by compile-time-generated module bootstraps. */
@FunctionalInterface
public interface ModuleBootstrap {
    void initialize(ModuleContext context) throws Throwable;
}
