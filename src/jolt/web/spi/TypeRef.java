package jolt.web.spi;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;

/** Captures a complete generic type for generated codec calls. */
public abstract class TypeRef<T> {
    private final Type type;

    protected TypeRef() {
        Type parent = getClass().getGenericSuperclass();
        if (!(parent instanceof ParameterizedType parameterized))
            throw new IllegalStateException("TypeRef requires a concrete type argument");
        type = parameterized.getActualTypeArguments()[0];
    }

    public final Type type() { return type; }
}
