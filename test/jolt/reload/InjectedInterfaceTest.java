package jolt.reload;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** Interfaces that a class written in Java could not forward, or could implement only through a generic superclass. */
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
                    interface Erased<T> { String put(T value); String put(List<Integer> value); }
                    interface Bounded<T> { <S extends T> String use(S item); }
                    interface Cloned { Object clone() throws Exception; }
                    private interface Hidden { default String name() { return "hidden"; } }
                    interface HiddenResult { Hidden use(); }
                    interface HiddenBound { <T extends Hidden> String use(T item); }

                    static abstract class AnyErased<T> implements Erased<T> {
                        public String put(T value) { return "T " + value; }
                        public String put(List<Integer> value) { return "list " + value; }
                    }
                    static abstract class AnyBounded<T> implements Bounded<T> {
                        public <S extends T> String use(S item) { return "used " + item.getClass().getSimpleName(); }
                    }

                    @jolt.api.Service public static class Implementation implements Inherited, Cloned, HiddenBound {
                        public String put(String value) { return "text " + value; }
                        public Object clone() { return "cloned"; }
                        public <T extends Hidden> String use(T item) { return "bound " + item.name(); }
                    }
                    @jolt.api.Service public static class Result implements HiddenResult {
                        public Hidden use() { return new Hidden() {}; }
                    }
                    @jolt.api.Service public static class ErasedTexts extends AnyErased<List<String>> {}
                    @jolt.api.Service public static class BoundedTexts extends AnyBounded<String[]> {}

                    @jolt.web.Controller public static class Caller {
                        private final String calls;

                        public Caller(Inherited inherited, Erased<List<String>> erased,
                                      Bounded<String[]> bounded, Cloned cloned, HiddenResult result, HiddenBound bound)
                                throws Exception {
                            calls = String.join(", ",
                                    ((Sink<String>) inherited).put("b"), ((TextSink) inherited).put("c"),
                                    erased.put(List.of("x")), erased.put(List.of(3)), bounded.use(new String[0]),
                                    "" + cloned.clone(), result.use().name(), bound.use(result.use()));
                        }

                        @jolt.web.Get("/calls") public jolt.web.HttpResponse<byte[]> calls() {
                            return jolt.web.HttpResponse.text(200, calls);
                        }
                    }
                }
                """);
        engine.initialize();

        assertEquals("text b, text c, T [x], list [3], used String[], cloned, hidden, bound hidden",
                get("/calls"), log::toString);
    }

    /** The type argument makes both methods equal, but callers that do not know it still use different descriptors. */
    @Test
    void overloadsThatTypeArgumentsMakeEqualAreBothForwarded() throws Throwable {
        write("ports/Overloaded.java",
                "package ports; public interface Overloaded<T> { String put(T value); String put(String value); }");
        write("ports/Texts.java", """
                package ports;
                @jolt.api.Service public class Texts implements Overloaded<String> {
                    public String put(String value) { return "text " + value; }
                }
                """);
        write("ports/Caller.java", """
                package ports;
                import jolt.web.*;
                @Controller public class Caller {
                    private final Overloaded<String> texts;
                    public Caller(Overloaded<String> texts) { this.texts = texts; }
                    private static <T> String generic(Overloaded<T> target, T value) { return target.put(value); }
                    private static String text(Overloaded<?> target, String value) { return target.put(value); }
                    @Get("/calls") public HttpResponse<byte[]> calls() {
                        return HttpResponse.text(200, generic(texts, "a") + ", " + text(texts, "b"));
                    }
                }
                """);
        engine.initialize();

        assertEquals("text a, text b", get("/calls"), log::toString);
    }
}
