package jolt.reload;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** Interfaces that a class can only implement without their type arguments, or that have several declarations of a method. */
class InjectedInterfaceTest extends EngineTest {
    @Test
    void referencesReachEveryDeclarationOfUnusualInterfaces() throws Throwable {
        write("ports/Ports.java", """
                package ports;
                import java.util.List;
                class Ports {
                    interface Sink<T> { String put(T value); }
                    interface TextSink { String put(String value); }
                    interface Inherited extends Sink<String>, TextSink {}
                    /** The type argument List<String> makes the parameters equal in class files. */
                    interface Erased<T> { String put(T value); String put(List<Integer> value); }
                    interface Bounded<T> { <S extends T> String use(S item); }
                    interface Cloned { Object clone() throws CloneNotSupportedException; }

                    static abstract class AnyErased<T> implements Erased<T> {
                        public String put(T value) { return "T " + value; }
                        public String put(List<Integer> value) { return "list " + value; }
                    }
                    static abstract class AnyBounded<T> implements Bounded<T> {
                        public <S extends T> String use(S item) { return "used " + item.getClass().getSimpleName(); }
                    }

                    @jolt.api.Service public static class Implementation implements Inherited, Cloned {
                        public String put(String value) { return "text " + value; }
                        public Object clone() { return "cloned"; }
                    }
                    @jolt.api.Service public static class ErasedTexts extends AnyErased<List<String>> {}
                    @jolt.api.Service public static class BoundedTexts extends AnyBounded<String[]> {}

                    @jolt.web.Controller public static class Caller {
                        private final String calls;

                        public Caller(Inherited inherited, Erased<List<String>> erased,
                                      Bounded<String[]> bounded, Cloned cloned)
                                throws Exception {
                            calls = String.join(", ",
                                    ((Sink<String>) inherited).put("b"), ((TextSink) inherited).put("c"),
                                    erased.put(List.of("x")), erased.put(List.of(3)), bounded.use(new String[0]),
                                    "" + cloned.clone());
                        }

                        @jolt.web.Get("/calls") public jolt.web.HttpResponse<byte[]> calls() {
                            return jolt.web.HttpResponse.text(200, calls);
                        }
                    }
                }
                """);
        engine.initialize();

        assertEquals("text b, text c, T [x], list [3], used String[], cloned",
                get("/calls"), log::toString);
    }

}
