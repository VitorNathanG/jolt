package jolt.testing;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import jolt.model.ModuleModel;
import jolt.model.ObjectGraph;
import jolt.model.TestModel;
import jolt.wiring.JavaText;

/** Writes the source that creates the objects for the tests of one class and calls the tests. */
final class RunnerSource {
    static final String SUFFIX = "Runner";

    /** A test that must have a result, or several with an index if its cases are known only at run time. */
    record Expected(int number, String type, String method, String name, boolean several) {
        String place() { return type + "." + name; }
    }

    /** The place of an object in the generated class of its module. */
    record Factory(String module, int index) {}

    private final TestModel model;
    private final ObjectGraph graph;
    private final Map<String, Factory> factories;
    private final List<String> objects;
    private final Map<String, String> fields = new HashMap<>();
    private final Set<String> reserved;
    private final StringBuilder source = new StringBuilder();
    private final List<TestModel.Created> extensions;
    private final List<Expected> expected = new ArrayList<>();
    /** Tests have their numbers in the order in which they are written. */
    private int number;

    /**
     * Gets the factories of all objects of the application, the number of the first test, and names that variables must not
     * have, because they would hide a package or class.
     */
    RunnerSource(TestModel model, String module, ObjectGraph graph, Map<String, Factory> factories, int firstNumber,
                 Set<String> reserved) {
        this.model = model;
        this.graph = graph;
        this.factories = factories;
        this.number = firstNumber;
        this.reserved = new HashSet<>(reserved);
        List<TestModel.Group> running = model.tests().all().filter(TestModel.Group::canRun).toList();
        this.extensions = running.stream().flatMap(group -> group.extensions().stream()).distinct().toList();
        this.objects = graph.closureOf(Stream.concat(running.stream().map(TestModel.Group::object), extensions.stream())
                .flatMap(created -> graph.targetsFor(created.model(), module).stream())
                .flatMap(targets -> targets.names().stream()).distinct().toList());
        for (int index = 0; index < objects.size(); index++) fields.put(objects.get(index), variable("object" + index));
    }

    /** The binary name of the class. */
    static String nameOf(TestModel model) { return model.packageName() + "." + simpleNameOf(model); }

    static String simpleNameOf(TestModel model) { return typeOf(model) + SUFFIX; }

    private static String typeOf(TestModel model) { return model.tests().object().type(); }

    /** The modules whose objects the tests need. */
    Set<String> modules() { return objects.stream().map(graph::moduleOf).collect(Collectors.toSet()); }

    /** The tests that the source declares. */
    List<Expected> expected() { return List.copyOf(expected); }

    private String variable(String name) {
        return MainSource.free(name, reserved);
    }

    String write() {
        line(0, "package " + model.packageName() + ";");
        line(0, "");
        line(0, "public final class " + simpleNameOf(model) + " implements jolt.test.TestRunner {");
        for (String object : objects) line(1, "private java.lang.Object " + fields.get(object) + ";");
        for (int index = 0; index < extensions.size(); index++)
            line(1, "private " + extensions.get(index).type() + " " + extensionField(index) + ";");
        if (!objects.isEmpty() || !extensions.isEmpty()) line(0, "");
        writeCreation();
        line(0, "");
        line(1, "@java.lang.Override");
        String tests = variable("tests");
        line(1, "public void addTo(jolt.test.TestList " + tests + ") {");
        writeGroup(model.tests(), List.of(), tests, 2);
        line(1, "}");
        line(0, "}");
        return source.toString();
    }

    private String extensionField(int index) { return variable("extension" + index); }

    private void writeCreation() {
        String receiver = variable("objects");
        String settings = variable("settings");
        line(1, "@java.lang.Override");
        line(1, "public void create(jolt.test.OpenObjects " + receiver + ", jolt.spi.Settings " + settings
                + ") throws java.lang.Throwable {");
        boolean checked = true;
        for (String object : objects) {
            Factory factory = factories.get(object);
            String call = ModuleModel.bootstrapOf(factory.module()) + "." + ModuleModel.factoryOf(factory.index());
            if (graph.isConfiguration(object)) {
                line(2, fields.get(object) + " = " + call + "(" + settings + ");");
                checked = false;
                continue;
            }
            if (!checked) line(2, settings + ".failIfInvalid();");
            checked = true;
            line(2, fields.get(object) + " = " + receiver + ".add(" + call + "("
                    + graph.targetsFor(object).stream().map(this::valueOf).collect(Collectors.joining(", ")) + "));");
        }
        if (!checked) line(2, settings + ".failIfInvalid();");
        for (int index = 0; index < extensions.size(); index++) {
            line(2, extensionField(index) + " = " + creation(extensions.get(index)) + ";");
            line(2, receiver + ".add(" + extensionField(index) + ");");
        }
        line(1, "}");
    }

    /** Unlike the result of List.of, the list answers questions about null. */
    private String valueOf(ObjectGraph.Targets targets) {
        List<String> names = targets.names().stream().map(fields::get).toList();
        return targets.list() ? "java.util.Collections.unmodifiableList(java.util.Arrays.asList(new java.lang.Object[] {"
                + String.join(", ", names) + "}))" : names.getFirst();
    }

    private String creation(TestModel.Created created) {
        List<ObjectGraph.Targets> targets = graph.targetsFor(created.model(), "");
        return "new " + created.type() + "(" + IntStream.range(0, targets.size())
                .mapToObj(index -> "(" + created.parameterTypes().get(index) + ") "
                        + (targets.get(index).list() ? "(java.util.List) " : "") + valueOf(targets.get(index)))
                .collect(Collectors.joining(", ")) + ")";
    }

    /** The groups around this one start with the outermost. The variable has the list to which the tests are added. */
    private void writeGroup(TestModel.Group group, List<TestModel.Group> around, String list, int depth) {
        if (!group.canRun()) return;
        for (String call : group.beforeAll()) line(depth, list + ".beforeAll(() -> " + call + ");");
        for (String call : group.afterAll()) line(depth, list + ".afterAll(() -> " + call + ");");
        for (TestModel.Created extension : group.extensions())
            line(depth, list + ".extension(() -> " + extensionField(extensions.indexOf(extension)) + ");");
        List<TestModel.Group> chain = Stream.concat(around.stream(), Stream.of(group)).toList();
        for (TestModel.Test test : group.tests()) if (test.disabled().isEmpty()) writeTest(test, chain, list, depth);
        for (TestModel.Group nested : group.nested()) {
            if (!nested.canRun()) continue;
            String inner = variable("nested" + chain.size());
            line(depth, list + ".nested(" + JavaText.literal(nested.name()) + ", " + inner + " -> {");
            writeGroup(nested, chain, inner, depth + 1);
            line(depth, "});");
        }
    }

    private void writeTest(TestModel.Test test, List<TestModel.Group> chain, String list, int depth) {
        String method = JavaText.literal(test.method());
        String limit = test.limitSeconds() == 0 ? ");" : ").limit(" + test.limitSeconds() + ");";
        String value = variable("value");
        // The variable has exactly the type of the parameter, so that no overloaded method is called instead.
        String argument = variable("argument");
        String typed = test.parameterType().map(type -> type + " " + argument + " = " + value + ";").orElse("");
        String cases = list + ".addCases(" + number + ", " + method + ", " + JavaText.literal(test.name()) + ", ";
        switch (test.content()) {
            case TestModel.Content.Once _ -> writeCall(test, "", test.name(), chain, list, limit, depth);
            case TestModel.Content.Literals(List<TestModel.Arguments> all) -> {
                for (TestModel.Arguments arguments : all)
                    writeCall(test, arguments.source(), test.name() + "(" + arguments.text() + ")", chain, list, limit, depth);
            }
            case TestModel.Content.FromMethod(String call) -> {
                line(depth, cases + "() -> " + call + ", " + value + " -> {");
                line(depth + 1, typed);
                writeBody(test.method(), argument, chain, depth + 1);
                line(depth, "}" + limit);
                expect(test, test.name(), chain, true);
            }
            case TestModel.Content.FromFile(TestModel.CaseFile file, String element, String codec) -> {
                line(depth, cases + "() -> jolt.test.CaseFile.<" + element + ">read(" + JavaText.literal(file.resource())
                        + ", (jolt.json.JsonCodec<java.util.List<" + element + ">>) (jolt.json.JsonCodec) " + codec + ".INSTANCE), "
                        + value + " -> {");
                line(depth + 1, typed);
                writeBody(test.method(), argument, chain, depth + 1);
                line(depth, "}" + limit);
                expect(test, test.name(), chain, true);
            }
            case TestModel.Content.AtRunTime _ -> {
                String named = variable("named");
                line(depth, list + ".addNamed(" + number + ", " + method + ", " + JavaText.literal(test.name()) + ", " + named
                        + " -> {");
                writeBody(chain, depth + 1, self -> named + ".run(" + self + "." + test.method() + "())");
                line(depth, "}" + limit);
                expect(test, test.name(), chain, true);
            }
        }
    }

    private void writeCall(TestModel.Test test, String arguments, String name, List<TestModel.Group> chain, String list,
                           String limit, int depth) {
        line(depth, list + ".add(" + number + ", " + JavaText.literal(test.method()) + ", " + JavaText.literal(name) + ", () -> {");
        writeBody(test.method(), arguments, chain, depth + 1);
        line(depth, "}" + limit);
        expect(test, name, chain, false);
    }

    private void expect(TestModel.Test test, String name, List<TestModel.Group> chain, boolean several) {
        expected.add(new Expected(number++, chain.getLast().name(), test.method(), name, several));
    }

    private void writeBody(String method, String arguments, List<TestModel.Group> chain, int depth) {
        writeBody(chain, depth, self -> self + "." + method + "(" + arguments + ")");
    }

    /** Creates an object of each class, and calls the setups from the outermost class and the teardowns in the reverse order. */
    private void writeBody(List<TestModel.Group> chain, int depth, UnaryOperator<String> call) {
        List<String> variables = new ArrayList<>();
        for (int index = 0; index < chain.size(); index++) {
            boolean self = index == chain.size() - 1;
            String name = variable(self ? "test" : chain.size() == 2 ? "outer" : "outer" + index);
            String creation = creation(chain.get(index).object());
            line(depth, "var " + name + " = " + (index == 0 ? creation : variables.getLast() + "." + creation) + ";");
            variables.add(name);
        }
        List<String> calls = new ArrayList<>();
        List<String> teardowns = new ArrayList<>();
        for (int index = 0; index < chain.size(); index++) {
            String name = variables.get(index);
            chain.get(index).before().forEach(method -> calls.add(name + "." + method + "();"));
            teardowns.addAll(0, chain.get(index).after().stream().map(method -> name + "::" + method).toList());
        }
        calls.add(call.apply(variables.getLast()) + ";");
        if (teardowns.isEmpty()) calls.forEach(statement -> line(depth, statement));
        else line(depth, "jolt.test.TestCall.run(() -> { " + String.join(" ", calls) + " }, " + String.join(", ", teardowns) + ");");
    }

    private void line(int depth, String text) {
        source.append(text.isEmpty() ? "" : "    ".repeat(depth)).append(text).append('\n');
    }
}
