package jolt.testing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Mistakes in tests that must be reported, because the tests would otherwise silently not run. */
@Execution(ExecutionMode.CONCURRENT)
class TestBuildErrorsTest {
    @TempDir
    private Path directory;
    private TestedApplication application;

    @BeforeEach
    void createModules() throws Exception {
        application = new TestedApplication(directory)
                .module("shop/Cart.java", "package shop; @jolt.api.Service public class Cart {}")
                .module("web/Page.java", "package web; @jolt.api.Service public class Page { public Page(shop.Cart cart) {} }");
    }

    static Stream<Arguments> mistakes() {
        return Stream.of(
                mistake("@Test private void a() {}", "a method with @Test must not be private"),
                mistake("@Test static void a() {}", "a method with @Test must not be static"),
                mistake("@Test int a() { return 1; }", "a method with @Test must return void"),
                mistake("@Test <T> void a() {}", "a method with @Test must not have type parameters"),
                mistake("@BeforeAll void a() {}", "a method with @BeforeAll must be static"),
                mistake("@After void a(int b) {}", "a method with @After must not have parameters"),
                mistake("@Test @Before void a() {}", "a method cannot have both @Test and @Before"),
                mistake("@Tests List<String> a() { return null; }", "a method with @Tests must return List<NamedTest>"),
                mistake("@Test void a(int b) {}", "a test with parameters needs @Case, @CasesFrom or @JsonCases"),
                mistake("@Test @Case({}) void a() {}", "a test with cases needs a parameter"),
                mistake("@Case(\"1\") void a(int b) {}", "the annotation needs a method with @Test or @Tests"),
                mistake("@Before @Limit(seconds = 1) void a() {}", "the annotation needs a method with @Test or @Tests"),
                mistake("@Test @Limit(seconds = 0) void a() {}", "a limit must be at least one second"),
                mistake("@Test @Disabled(\" \") void a() {}", "@Disabled needs a reason"),
                mistake("@Test @Case(\"1\") @CasesFrom(\"b\") void a(int b) {}", "only one of @Case, @CasesFrom and @JsonCases"),
                mistake("@Tests @Case(\"1\") List<NamedTest> a() { return null; }", "a method with @Tests cannot have cases"),
                mistake("@Test @Case(\"x\") void a(int b) {}", "\"x\" is not a value of int"),
                mistake("@Test @Case(\"256\") void a(byte b) {}", "\"256\" is not a value of byte"),
                mistake("@Test @Case(\"True\") void a(boolean b) {}", "\"True\" is not a value of boolean"),
                mistake("@Test @Case(\"BLUE\") void a(Thread.State b) {}", "\"BLUE\" is not a value of java.lang.Thread$State"),
                mistake("@Test @Case(\"1\") void a(List<String> b) {}", "@Case cannot have values of java.util.List"),
                mistake("@Test @Case({\"1\", \"2\"}) void a(int b) {}", "a case has 2 values, but the test has 1 parameter"),
                mistake("@Test @CasesFrom(\"b\") void a(int b) {}", "needs a static method b without parameters"),
                mistake("List<Integer> b() { return null; } @Test @CasesFrom(\"b\") void a(int b) {}", "needs a static method b"),
                mistake("static int[] b() { return null; } @Test @CasesFrom(\"b\") void a(int b) {}", "must return a List"),
                mistake("static List<String> b() { return null; } @Test @CasesFrom(\"b\") void a(int b) {}",
                        "the parameter cannot receive the elements of b, which are java.lang.String"),
                mistake("@Test @JsonCases(\"none.json\") void a(int b) {}", "there is no file none.json"),
                mistake("@Test @JsonCases(\"inner/x.json\") void a(int b) {}", "there is no file inner/x.json"),
                mistake("@Test @JsonCases(\"x.json\\0\") void a(int b) {}", "there is no file x.json"),
                mistake("@Test @JsonCases(\"x.json\") void a(Thread b) {}", "java.lang.Thread"),
                mistake("@Test @Case(\"1\") @Case.All({@Case(\"2\"), @Case(\"3\")}) void a(int b) {}", "repeat @Case instead"),
                mistake("@Test @Case.All({}) void a(int b) {}", "repeat @Case instead of writing @Case.All"),
                mistake("@Test @Case(\"1e100\") void a(float b) {}", "\"1e100\" is not a value of float"),
                mistake("@Test @Case(\"1e-400\") void a(double b) {}", "\"1e-400\" is not a value of double"),
                mistake("@Test @Case(\"0x0.ap-1100\") void a(double b) {}", "\"0x0.ap-1100\" is not a value of double"),
                mistake("static class Inner { @Test void a() {} }", "the tests of shop.CartTest$Inner do not run"),
                mistake("@Nested class Inner { @Before void a() {} }", "a class with @Nested needs a test"),
                mistake("@Test @CasesFrom(\"b\") void a(int b, int c) {}", "must have one parameter"),
                mistake("@Nested static class Inner { @Test void a() {} }", "a class with @Nested must be an inner class"),
                mistake("@Nested private class Inner { @Test void a() {} }", "a class with @Nested must be an inner class"),
                mistake("@Nested class Inner extends CartTest { @Test void a() {} }", "must not extend a class around it"),
                mistake("@Nested class Inner { Inner(Cart cart) {} @Test void a() {} }", "a nested class cannot receive objects"),
                mistake("void b() { class Local { @Test void a() {} } }", "the tests of shop.CartTest$1Local do not run"),
                mistake("CartTest() {} CartTest(Cart cart) {}", "the class must have exactly one constructor"),
                mistake("private CartTest() {}", "the constructor must not be private"),
                mistake("CartTest(Runnable task) {}", "no bean implements java.lang.Runnable required by shop.CartTest"),
                mistake("CartTest(jolt.json.JsonCodec<String> codec) {}", "a test cannot receive a JsonCodec"),
                mistake("int missing = unknown;", "cannot find symbol"));
    }

    private static Arguments mistake(String members, String message) { return Arguments.of(members, message); }

    @ParameterizedTest
    @MethodSource("mistakes")
    void mistakeInAClassIsAnErrorWithItsPlace(String members, String message) throws Exception {
        application.test("shop/CartTest.java", "package shop;\nclass CartTest {\n@Test void valid() { Trace.add(\"wrong\"); }\n"
                + members + "\n}");
        if (members.contains("x.json")) application.testFile("shop/x.json", "[1]").testFile("shop/inner/x.json", "[1]");
        TestedApplication.Run run = application.run().requireFailed(message, "compile error [shop] ");
        assertEquals(List.of("shop not run, because its tests have errors"), run.counts(), run::text);
        // The class is in the second line, and its mistake in the fourth one.
        int line = message.equals("the class must have exactly one constructor") ? 2 : 4;
        if (!message.contains("$1Local")) assertTrue(run.text().contains("CartTest.java:" + line + ":"), run::text);
        assertEquals(List.of(), application.trace());
    }

    static Stream<Arguments> otherClasses() {
        return Stream.of(
                mistake("abstract class Other { @Test void a() {} }", "@Test has no effect here"),
                mistake("interface Other { @Test default void a() {} }", "@Test has no effect here"),
                mistake("record Other() { @Before void a() {} }", "@Before has no effect here"),
                mistake("@Disabled(\"x\") class Other {}", "the annotation has no effect"),
                mistake("class Other<T extends Cart> { Other(T cart) {} @Test void a() {} }", "must not have type parameters"),
                mistake("@Nested class Other { @Test void a() {} }", "@Nested needs a class inside another one"),
                mistake("@Disabled(\"x\") class Skip implements TestExtension { public void around(TestInfo a, TestCall b) {} }"
                        + " @With(Skip.class) class Other { @Test void a() {} }", "an extension can have only the annotation @EveryRun"),
                mistake("abstract class Base<T> { @Test @JsonCases(\"a.json\") void a(T b) {} } class Other extends Base<String> {}",
                        "the parameter of a test must not have a type variable"),
                mistake("abstract class Base { @Nested class Inner { @Test void a() {} } }"
                        + " class Other extends Base { class Inner extends Base.Inner { @Override void a() {} } }",
                        "the class hides shop.Base.Inner, which has tests"),
                mistake("abstract class Base { @Tests List<NamedTest> a() { return null; } }"
                        + " class Other extends Base { @Override ArrayList<NamedTest> a() { return null; } }",
                        "the method overrides one with @Tests, so it needs the annotation too"),
                mistake("abstract class Contract { @Test void a() {} } class Other { @Nested class One extends Contract {}"
                        + " class Two extends Contract {} }", "the tests of shop.Other$Two do not run"),
                mistake("abstract class Contract { @Test void a() {} } class Other extends Contract {"
                        + " Object b() { return new Contract() {}; } }", "the tests of shop.Other$1 do not run"),
                mistake("class Other { static class Base { @Test void a() {} } @Nested class One extends Base {} }",
                        "the tests of shop.Other$Base do not run"),
                mistake("class Other { void b() { class Local { @Limit(seconds = 1) void a() {} } } }", "is declared in a method"),
                mistake("@Disabled(\" \") class Other { @Test void a() {} }", "@Disabled needs a reason"),
                mistake("class Other { <T> Other(Cart cart) {} @Test void a() {} }", "the constructor must not have type parameters"),
                mistake("class Other { private record Item(int a) {} @Test @JsonCases(\"a.json\") void a(Item b) {} }",
                        "must be able to use the parameter type"),
                mistake("@jolt.api.Service class Other {}", "a class of the tests is no object of the application"),
                mistake("@jolt.api.Config(\"other\") record Other(int a) {}", "a class of the tests is no object of the application"),
                mistake("@jolt.web.Controller class Other {}", "a class of the tests is no object of the application"),
                mistake("class Other { @jolt.api.Provides static StringBuilder a() { return null; } }",
                        "a method of the tests provides no object of the application"),
                mistake("abstract class Base { @Test void a() {} } class Other extends Base { @Override void a() {} }",
                        "the method overrides one with @Test, so it needs the annotation too"),
                mistake("abstract class Skip implements TestExtension {} @With(Skip.class) class Other { @Test void a() {} }",
                        "the extension shop.Skip must be a class of the tests that can be created"),
                mistake("class Cart {}", "the module already has a class shop.Cart"),
                mistake("class JoltModuleTests {}", "the name shop.JoltModuleTests is reserved"),
                mistake("class CartTestRunner {}", "the name shop.CartTestRunner is reserved for a generated class"));
    }

    @ParameterizedTest
    @MethodSource("otherClasses")
    void mistakeInAnotherClassIsAnError(String text, String message) throws Exception {
        application.test("shop/CartTest.java", "package shop;\nclass CartTest { @Test void valid() { Trace.add(\"wrong\"); } }")
                .test("shop/Other.java", "package shop;\n" + text);
        application.run().requireFailed(message);
        assertEquals(List.of(), application.trace());
    }

    static Stream<Arguments> misplacedFiles() {
        return Stream.of(Arguments.of("other/src/test/java/other/OtherTest.java", "other/src/test", "there is no module other"),
                Arguments.of("other/src/test/resources/other/cases.json", "other/src/test", "there is no module other"),
                Arguments.of("shop/src/test/notes.txt", "", "only the directories java and resources can be here"),
                Arguments.of("shop/src/test/kotlin/A.kt", "shop/src/test/kotlin", "only the directories java and resources can be here"),
                Arguments.of("shop/src/test/java/shop/notes.txt", "", "only Java sources can be here"),
                Arguments.of("shop/src/test/java/shop/cases.json", "", "only Java sources can be here"),
                Arguments.of("shop/src/test/java/module-info.java", "", "tests belong to the module that they test"),
                Arguments.of("shop/src/test/resources/shop/notes.txt", "", "only JSON files that tests name can be here"),
                Arguments.of("shop/src/test/resources/shop/Other.java", "", "only JSON files that tests name can be here"),
                Arguments.of("shop/src/test/resources/shop/unused.json", "", "no test names this file with @JsonCases"));
    }

    @ParameterizedTest
    @MethodSource("misplacedFiles")
    void misplacedFileIsAnError(String file, String named, String message) throws Exception {
        application.test("shop/CartTest.java", "package shop;\nclass CartTest { @Test void valid() {} }").file(file, "[]");
        application.run().requireFailed(application.source.resolve(named.isEmpty() ? file : named) + ": " + message);
    }

    @Test
    void javaFilesOutsideOfModulesAreAnError() throws Exception {
        application.test("shop/CartTest.java", "package shop;\nclass CartTest { @Test void valid() { Trace.add(\"wrong\"); } }")
                .file("Loose.java", "").file("tools/scripts/Tool.java", "");
        application.run().requireFailed("Java files outside of a module: [Loose.java, tools/scripts/Tool.java]"
                + " — the sources of a module are in <module>/src/main/java");
        assertEquals(List.of(), application.trace());
    }

    @Test
    void hiddenFilesAreIgnored() throws Exception {
        application.test("shop/CartTest.java", "package shop;\nclass CartTest { @Test void valid() {} }")
                .file(".DS_Store", "").file("shop/src/test/.notes", "").file("shop/src/test/java/.idea/Wrong.java", "wrong")
                .file("shop/src/test/resources/.notes", "").file(".idea/src/test/java/Wrong.java", "wrong");
        application.run().requirePassed();
    }

    @Test
    void directoryWithoutATestIsAnError() throws Exception {
        String none = "no tests in " + application.source + " — those of a module are in <module>/src/test/java";
        assertEquals(List.of(none), application.run().requireFailed().notes());
        Files.createDirectories(application.testPath("shop/Helper.java").getParent());
        assertEquals(List.of(none), application.run().requireFailed().notes());
        Path cases = application.source.resolve("shop/src/test/resources/cases.json");
        application.file("shop/src/test/resources/cases.json", "[]");
        application.run().requireFailed(application.source.resolve("shop/src/test") + ": there is no test");
        Files.delete(cases);
        application.test("shop/Helper.java", "package shop;\nclass Helper {}");
        application.run().requireFailed(application.source.resolve("shop/src/test") + ": there is no test");
    }

    @Test
    void packageOfAnotherModuleIsAnError() throws Exception {
        application.testFile("shop/PageTest.java", "package web; class PageTest { @jolt.test.Test void a() {} }");
        application.run().requireFailed("the package web belongs to the module web");
    }

    /** The tests of the module can use a package below that of another module, whose sources all are in longer ones. */
    @Test
    void mainPackageOfAnotherModuleIsAnErrorButAPackageBesideItIsNot() throws Exception {
        application.module("tools/A.java", "package com.acme.a; public class A {}").module("tools/B.java", "package com.acme.b; public class B {}")
                .test("shop/CartTest.java", "package com.acme.shop;\nclass CartTest { @Test void a() {} }");
        assertEquals(List.of("shop 1 passed"), application.run().requirePassed().counts());
        application.run("shop/com.acme.shop.CartTest").requirePassed();
        application.test("shop/CartTest.java", "package com.acme;\nclass CartTest { @Test void a() {} }");
        application.run().requireFailed("the package com.acme belongs to the module tools");
    }

    @Test
    void errorsInOneModuleDoNotStopTheOthers() throws Exception {
        application.test("shop/CartTest.java", "package shop;\nclass CartTest { @Test void broken() { unknown(); } }")
                .test("web/PageTest.java", "package web;\nclass PageTest { PageTest(Page page) {} @Test void works() {} }");
        TestedApplication.Run run = application.run().requireFailed("cannot find symbol");
        assertEquals(List.of("web 1 passed", "shop not run, because its tests have errors"), run.counts());
        application.run("web").requirePassed();
        application.run("shop").requireFailed("cannot find symbol");
    }

    @Test
    void applicationWithErrorsRunsNoTests() throws Exception {
        application.test("shop/CartTest.java", "package shop;\nclass CartTest { @Test void works() { Trace.add(\"wrong\"); } }")
                .module("web/Page.java", "package web; @jolt.api.Service public class Page { public Page(Runnable task) {} }");
        assertEquals(List.of(), application.run().requireFailed("no bean implements java.lang.Runnable").report());
        application.module("web/Page.java", "package web; import jolt.test.Test; class Page {}");
        assertEquals(List.of(), application.run().requireFailed("package jolt.test does not exist").report());
        assertEquals(List.of(), application.trace());
    }

    @Test
    void exportsAreEnforcedExceptInTheOwnModule() throws Exception {
        application.module("closed/module-info.java", "module closed { requires jolt; }")
                .module("closed/Door.java", "package closed; @jolt.api.Service public class Door { int own = new closed.inner.Room().size; }")
                .module("closed/inner/Room.java", "package closed.inner; public class Room { public int size = 3; }")
                .test("closed/DoorTest.java", """
                        package closed;
                        class DoorTest {
                            final Door door;
                            DoorTest(Door door) { this.door = door; }
                            @Test void ownPackagesAreVisible() { assertEquals(new closed.inner.Room().size, door.own); }
                        }
                        """);
        application.run().requirePassed();
        application.test("shop/CartTest.java", "package shop;\nclass CartTest { @Test void a() { new closed.inner.Room(); } }");
        application.run().requireFailed("package closed.inner is not visible");
    }

    @Test
    void lowerModuleCanBeTestedWithAHigherOne() throws Exception {
        application.test("shop/CartTest.java", "package shop;\nclass CartTest { CartTest(web.Page page) {} @Test void a() {} }");
        application.run().requirePassed();
    }

    @ParameterizedTest
    @MethodSource("unknownNames")
    void selectionWithoutATestIsAnError(String name) throws Exception {
        application.test("shop/CartTest.java", "package shop;\nclass CartTest { @Test void a() { Trace.add(\"wrong\"); } }");
        application.run(name, "shop/CartTest.a").requireFailed("no test has the name " + name);
        assertEquals(List.of(), application.trace());
    }

    static Stream<String> unknownNames() {
        return Stream.of("web", "other/CartTest", "shop/Cart", "shop/CartTest.b", "shop/CartTest.a.b", "shop/", "CartTest");
    }

    /** The methods have equal names, but those without a modifier do not override each other. */
    @Test
    void methodThatTheRunnerCannotCallIsAnError() throws Exception {
        application.module("shop/support/Any.java", "package shop.support; class Any {}")
                .test("shop/support/CartTests.java", """
                        package shop.support;
                        public abstract class CartTests { @Before void setup() {} @Test void works() {} static List<Integer> b() { return null; } @Test @CasesFrom("b") public void c(int d) {} }
                        """)
                .test("shop/CartTest.java", """
                        package shop;
                        class CartTest extends shop.support.CartTests { @Before void setup() {} @Test void works() {} }
                        """);
        application.run().requireFailed("CartTests.java:2", "the method must be public, because shop.CartTest is in another package",
                "the method must be public, because a class in another package uses it");
    }

    /** The last class does not inherit the first test, and a call would run the one of the class between them. */
    @Test
    void testThatIsNotInheritedAcrossAnotherPackageIsAnError() throws Exception {
        application.module("shop/support/Any.java", "package shop.support; class Any {}")
                .test("shop/First.java", "package shop;\npublic abstract class First { @Test void works() { assertTrue(false); } }")
                .test("shop/support/Middle.java",
                        "package shop.support;\npublic abstract class Middle extends shop.First { @Test public void works() {} }")
                .test("shop/CartTest.java", "package shop;\nclass CartTest extends shop.support.Middle {}");
        application.run().requireFailed("First.java:2", "the method must be public, because shop.support.Middle is in another package");
    }

    @Test
    void equalNamesForSelectionAreAnError() throws Exception {
        application.test("shop/other/Inner.java", "package Outer;\nclass Inner { @Test void a() {} }")
                .test("shop/Outer.java", "package shop;\nclass Outer { @Nested class Inner { @Test void a() {} } }");
        application.run().requireFailed("two classes with tests have the name Outer.Inner");
    }

    @Test
    void namesOfGeneratedAndImportedClassesAreErrors() throws Exception {
        application.module("shop/CartTestRunner.java", "package shop; class CartTestRunner {}")
                .test("shop/CartTest.java", "package shop;\nclass CartTest { @Test void a() {} }")
                .module("checks/Any.java", "package TestMain.checks; class Any {}")
                .test("checks/AnyTest.java", "package TestMain.checks;\nclass AnyTest { @Test void a() {} }")
                .test("web/shop.java", "package web;\nclass shop {}")
                .test("web/PageTest.java", "package web;\nclass PageTest { PageTest(Page page) {} @Test void a() {} }")
                .module("jobs/Any.java", "package Process.jobs; class Any {}")
                .test("jobs/AnyTest.java", "package Process.jobs;\nclass AnyTest { @Test void a() {} }");
        application.run().requireFailed("the name shop.CartTestRunner is reserved for a generated class",
                "the package Process.jobs starts with the name of a class that Java imports everywhere",
                "the package TestMain.checks starts with the name of the generated main class",
                "a class with the name shop hides a package");
        application.module("shop/JoltModuleTests.java", "package shop; class JoltModuleTests {}");
        application.run("shop").requireFailed("the name shop.JoltModuleTests is reserved for a generated class");
    }

    /** The class in the main package calls the test, which is in another package. */
    @Test
    void classInTheMainPackageCanHideThePackageOfATest() throws Exception {
        application.module("tools/com.java", "package com.acme; class com {}")
                .test("tools/PartTest.java", "package com.acme.part;\nclass PartTest { @Test void a() {} }");
        application.run().requireFailed("a class with the name com hides a package that the generated source of com.acme.JoltModuleTests needs");
        application.module("tools/com.java", "package com.acme; class jolt {}")
                .test("tools/PartTest.java", "package Record.part;\nclass PartTest { @Test void a() {} }");
        application.run().requireFailed("a class with the name jolt hides a package", "a class with the name Record hides a package");
    }

    @Test
    void filesThatCannotBeReadAsTestsAreErrors() throws Exception {
        application.test("shop/CartTest.java", "package shop;\nclass CartTest { @Test void a() {} }");
        Path link = Files.createSymbolicLink(application.source.resolve("shop/src/test/java/shop/again"), application.source);
        application.run().requireFailed(link + ": links to directories are not followed");
        Files.delete(link);
        link = Files.createSymbolicLink(application.source.resolve("web/src/test"), application.source.resolve("shop/src/test"));
        application.run().requireFailed(link + ": links to directories are not followed");
        Files.delete(link);
        Path tests = application.source.resolve("web/src/test");
        Files.writeString(tests, "");
        application.run().requireFailed(tests + ": this must be a directory");
        Files.delete(tests);
        link = Files.createSymbolicLink(application.source.resolve("shop/src/test/resources"), application.source);
        application.run().requireFailed(link + ": links to directories are not followed");
        Files.delete(link);
        Path settings = Files.createSymbolicLink(application.source.resolve("application-test.properties"), Path.of("missing"));
        application.run().requireFailed(settings + ": this must be a file");
        Files.delete(settings);
        Path source = application.testPath("shop/Latin.java");
        Files.write(source, new byte[] {'/', '/', (byte) 0xe9});
        application.run().requireFailed("not valid UTF-8: " + source);
    }

    @Test
    void placesThatCannotBeUsedAreErrors() throws Exception {
        application.test("shop/CartTest.java", "package shop;\nclass CartTest { @Test void a() {} }");
        application.storeIn(application.source.resolve("work/tests"));
        application.run().requireFailed("which must not be in the source root");
        assertTrue(Files.notExists(application.source.resolve("work")));
        application.storeIn(directory.resolve("with:colon"));
        application.run().requireFailed("a class path cannot have a path with \":\"");
    }
}
