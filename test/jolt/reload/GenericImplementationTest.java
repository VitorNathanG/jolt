package jolt.reload;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** Which classes implement an interface with certain type arguments, through the hierarchy of their supertypes. */
class GenericImplementationTest extends EngineTest {
    @Test
    void typeArgumentsCountThroughSuperclassesOfOtherModules() throws Throwable {
        write("ports/Port.java", "package ports; public interface Port<T> { default String name() { return getClass().getSimpleName(); } }");
        write("ports/Swapped.java", "package ports; public class Swapped<A, B> implements Port<B> {}");
        write("ports/Plain.java", "package ports; public class Plain implements Port<String> {}");
        write("ports/Fixed.java", "package ports; public class Fixed<T> extends Plain {}");
        write("ports/Mapped.java",
                "package ports; public class Mapped<T> implements Port<java.util.Map<T[], ? extends Object>> {}");
        write("ports/Outer.java", """
                package ports;
                public class Outer<T> {
                    public class Same implements Port<T> {}
                    public class Text implements Port<String> {}
                    public static class Nested implements Port<String> {}
                }
                """);
        write("web/Implementations.java", """
                package web.with$dollar;
                import jolt.api.Service;
                import ports.*;
                public class Implementations {
                    static class Middle<T> extends Swapped<Integer, T> {}
                    @Service public static class Through$Two extends Middle<String> {}
                    @Service public static class OtherArgument extends Middle<Integer> {}
                    @Service public static class Generic<T> extends Swapped<T, String> {}
                    @Service public static class OfMapped extends Mapped<String> {}
                    @Service public static class OfFixed extends Fixed<Integer> {}
                    @Service public static class OfRaw extends Fixed {}
                    @Service public static class OfSame extends Outer<String>.Same {
                        public OfSame() { new Outer<String>().super(); }
                    }
                    @Service public static class OfRawOuter extends Outer.Text {
                        public OfRawOuter() { new Outer().super(); }
                    }
                    @Service public static class OfNested extends Outer.Nested {}
                }
                """);
        write("web/Web.java", """
                package web;
                import java.util.*;
                import java.util.stream.Collectors;
                import jolt.web.*;
                import ports.Port;
                @Controller public class Web {
                    private final String names;
                    public Web(List<Port<String>> ports, Port<Map<String[], ?>> mapped) {
                        names = ports.stream().map(Port::name).sorted().collect(Collectors.joining(" ")) + ", " + mapped.name();
                    }
                    @Get("/names") public HttpResponse<byte[]> names() { return HttpResponse.text(200, names); }
                }
                """);
        engine.initialize();

        assertEquals("Generic OfFixed OfNested OfSame Through$Two, OfMapped", get("/names"), log::toString);
    }

    /** Java forbids a wildcard as an argument of a superclass, but the compiler accepts it for the class around one. */
    @Test
    void wildcardOfTheClassAroundASuperclassStaysAWildcard() throws Throwable {
        write("web/Implementations.java", """
                package web;
                import java.util.*;
                import jolt.api.Service;
                interface Port<T> { default String name() { return getClass().getSimpleName(); } }
                class Outer<T> {
                    class Same implements Port<T> {}
                    class Listed implements Port<List<T>> {}
                    class Upper implements Port<Set<? extends T>> {}
                }
                class Numbers<T extends Number> {
                    class Upper implements Port<Set<? extends T>> {}
                }
                class Integers<U extends Integer> {
                    class Upper extends Numbers<U>.Upper { Upper() { new Numbers<U>().super(); } }
                }
                public class Implementations {
                    @Service public static class OfText implements Port<String> {}
                    @Service public static class OfAny extends Outer<?>.Same {
                        public OfAny() { new Outer<String>().super(); }
                    }
                    @Service public static class OfSuper extends Outer<? super String>.Same {
                        public OfSuper() { new Outer<String>().super(); }
                    }
                    @Service public static class OfListed extends Outer<? super String>.Listed {
                        public OfListed() { new Outer<String>().super(); }
                    }
                    @Service public static class OfUpper extends Outer<? extends Number>.Upper {
                        public OfUpper() { new Outer<Integer>().super(); }
                    }
                    @Service public static class OfBound extends Numbers<?>.Upper {
                        public OfBound() { new Numbers<Integer>().super(); }
                    }
                    @Service public static class OfLastBound extends Integers<?>.Upper {
                        public OfLastBound() { new Integers<Integer>().super(); }
                    }
                }
                """);
        write("web/Web.java", """
                package web;
                import java.util.*;
                import java.util.stream.Collectors;
                import jolt.web.*;
                @Controller public class Web {
                    private final String names;
                    public Web(Port<String> text, Port<List<? super String>> listed, List<Port<Set<? extends Number>>> upper) {
                        names = text.name() + ", " + listed.name() + ", "
                                + upper.stream().map(Port::name).sorted().collect(Collectors.joining(" "));
                    }
                    @Get("/names") public HttpResponse<byte[]> names() { return HttpResponse.text(200, names); }
                }
                """);
        engine.initialize();

        assertEquals("OfText, OfListed, OfBound OfLastBound OfUpper", get("/names"), log::toString);
    }
}
