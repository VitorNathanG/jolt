package jolt.wiring;

import java.lang.annotation.Annotation;
import java.lang.classfile.AnnotationValue;
import java.lang.classfile.Signature;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import jolt.api.Config;
import jolt.api.Provides;
import jolt.api.Service;
import jolt.model.ObjectModel;
import jolt.model.Position;
import jolt.model.TestModel;
import jolt.source.JavaText;
import jolt.test.After;
import jolt.test.AfterAll;
import jolt.test.Before;
import jolt.test.BeforeAll;
import jolt.test.Case;
import jolt.test.CasesFrom;
import jolt.test.Disabled;
import jolt.test.EveryRun;
import jolt.test.JsonCases;
import jolt.test.Limit;
import jolt.test.Nested;
import jolt.test.Test;
import jolt.test.Tests;
import jolt.test.With;
import jolt.web.Controller;

/** Reads and validates the classes with tests of one module. */
final class TestReader {
    /** What a method is for. */
    private enum Role {
        TEST(Test.class), TESTS(Tests.class), BEFORE(Before.class), AFTER(After.class), BEFORE_ALL(BeforeAll.class),
        AFTER_ALL(AfterAll.class);

        private final Class<? extends Annotation> annotation;

        Role(Class<? extends Annotation> annotation) { this.annotation = annotation; }

        boolean isTest() { return this == TEST || this == TESTS; }
        boolean isStatic() { return this == BEFORE_ALL || this == AFTER_ALL; }

        @Override public String toString() { return "@" + annotation.getSimpleName(); }
    }

    private static final List<Class<? extends Annotation>> DETAILS =
            List.of(Case.class, Case.All.class, CasesFrom.class, JsonCases.class, Disabled.class, Limit.class);
    private static final List<Class<? extends Annotation>> ON_CLASSES =
            List.of(With.class, Disabled.class, Nested.class, EveryRun.class);
    /** Jolt creates objects of such classes only in the application. */
    private static final List<Class<? extends Annotation>> OBJECTS = List.of(Service.class, Controller.class, Config.class);
    private static final String TESTS_RESULT = "java.util.List<jolt.test.NamedTest>";

    /** A method by its owner, name and erased descriptor. */
    private record MethodKey(String owner, String name, String descriptor) {
        static MethodKey of(CompiledMethod method) {
            return new MethodKey(method.owner().binaryName(), method.name(), method.file().methodTypeSymbol().descriptorString());
        }
    }

    /** What the classes around a nested one determine for it. */
    private record Outer(Optional<String> disabled, Set<String> extensions, List<CompiledClass> classes) {}

    private final String mainPackage;
    private final ClassFinder classes;
    private final PositionReader positions;
    private final ModuleErrors errors;
    private final Map<Path, String> caseFiles;
    private final Map<String, String> codecs;
    private final List<CompiledClass> own;
    private final Set<MethodKey> usedMethods = new HashSet<>();
    /** The classes whose own objects run tests, or that are disabled. */
    private final Set<String> scheduled = new HashSet<>();
    /** Classes with tests, and superclasses of them. */
    private final Set<String> usedClasses = new HashSet<>();
    private final Set<String> usedExtensions = new HashSet<>();

    TestReader(String mainPackage, ClassFinder classes, PositionReader positions, ModuleErrors errors, Map<Path, String> caseFiles,
               Map<String, String> codecs) {
        this.mainPackage = mainPackage;
        this.classes = classes;
        this.positions = positions;
        this.errors = errors;
        this.caseFiles = caseFiles;
        this.codecs = codecs;
        this.own = classes.ownClasses();
    }

    List<TestModel> read() {
        for (CompiledClass type : own) {
            if (OBJECTS.stream().anyMatch(type::has))
                errors.add(type, "a class of the tests is no object of the application, so the test must create it");
            for (CompiledMethod method : type.methods()) validate(method);
        }
        if (!errors.isEmpty()) return List.of();
        List<TestModel> tests = new ArrayList<>();
        Map<String, PackageReader> packages = new HashMap<>();
        for (CompiledClass type : own)
            if (type.enclosing().isEmpty() && type.isOrdinary() && !type.isAbstract() && hasTests(type, Set.of()))
                tests.add(packages.computeIfAbsent(type.packageName(), PackageReader::new).read(type));
        if (errors.isEmpty()) rejectWithoutEffect();
        if (errors.isEmpty()) packages.values().forEach(reader -> reader.addCodecs());
        return tests;
    }

    /** Whether a class that the tests use depends on something that Jolt cannot see. */
    boolean needsEveryRun() {
        return own.stream().anyMatch(type -> type.has(EveryRun.class)
                && (usedClasses.contains(type.binaryName()) || usedExtensions.contains(type.binaryName())));
    }

    private static List<Role> rolesOf(CompiledMethod method) {
        return Stream.of(Role.values()).filter(role -> method.has(role.annotation)).toList();
    }

    private static Optional<Role> roleOf(CompiledMethod method) { return rolesOf(method).stream().findFirst(); }

    /** Checks what does not depend on the class that inherits the method. */
    private void validate(CompiledMethod method) {
        if (method.has(Provides.class)) errors.add(method, "a method of the tests provides no object of the application");
        List<Role> roles = rolesOf(method);
        boolean hasDetails = DETAILS.stream().anyMatch(method::has);
        if (roles.isEmpty()) {
            if (hasDetails) errors.add(method, "the annotation needs a method with @Test or @Tests");
            return;
        }
        if (roles.size() > 1) {
            errors.add(method, "a method cannot have both " + roles.get(0) + " and " + roles.get(1));
            return;
        }
        Role role = roles.getFirst();
        if (hasDetails && !role.isTest()) errors.add(method, "the annotation needs a method with @Test or @Tests");
        if (method.isPrivate()) errors.add(method, "a method with " + role + " must not be private");
        if (method.isStatic() != role.isStatic())
            errors.add(method, "a method with " + role + (role.isStatic() ? " must be static" : " must not be static"));
        if (!method.signature().typeParameters().isEmpty())
            errors.add(method, "a method with " + role + " must not have type parameters");
        if (role != Role.TEST && method.file().methodTypeSymbol().parameterCount() > 0)
            errors.add(method, "a method with " + role + " must not have parameters");
        if (role == Role.TESTS) {
            if (!TypeRules.nameOf(method.signature().result()).equals(TESTS_RESULT))
                errors.add(method, "a method with @Tests must return List<NamedTest>");
        } else if (!method.file().methodTypeSymbol().returnType().equals(ConstantDescs.CD_void))
            errors.add(method, "a method with " + role + " must return void");
        if (method.has(Disabled.class) && method.textOf(Disabled.class).orElseThrow().isBlank())
            errors.add(method, "@Disabled needs a reason");
        if (method.has(Limit.class) && limitOf(method) < 1) errors.add(method, "a limit must be at least one second");
        if (role.isTest()) validateCases(method, role);
    }

    private static int limitOf(CompiledMethod method) {
        return method.valueOf(Limit.class).map(value -> ((AnnotationValue.OfInt) value).intValue()).orElse(0);
    }

    private void validateCases(CompiledMethod method, Role role) {
        boolean isEmpty = method.valueOf(Case.All.class).filter(all -> ((AnnotationValue.OfArray) all).values().isEmpty()).isPresent();
        if (isEmpty || method.has(Case.class) && method.has(Case.All.class))
            errors.add(method, "repeat @Case instead of writing @Case.All");
        long kinds = Stream.of(method.has(Case.class) || method.has(Case.All.class), method.has(CasesFrom.class),
                method.has(JsonCases.class)).filter(present -> present).count();
        int parameters = method.file().methodTypeSymbol().parameterCount();
        if (kinds > 1) errors.add(method, "a test can have only one of @Case, @CasesFrom and @JsonCases");
        else if (kinds == 1 && role == Role.TESTS) errors.add(method, "a method with @Tests cannot have cases");
        else if (kinds == 1 && parameters == 0) errors.add(method, "a test with cases needs a parameter");
        else if (kinds == 0 && parameters > 0)
            errors.add(method, "a test with parameters needs @Case, @CasesFrom or @JsonCases");
        else if (kinds == 1 && parameters > 1 && !method.has(Case.class) && !method.has(Case.All.class))
            errors.add(method, "a test with @CasesFrom or @JsonCases must have one parameter; a record can hold several values");
    }

    /** The class and its superclasses among the tests, from the topmost. */
    private List<CompiledClass> hierarchyOf(CompiledClass type) {
        List<CompiledClass> hierarchy = new ArrayList<>();
        Optional<CompiledClass> current = Optional.of(type);
        while (current.isPresent()) {
            CompiledClass found = current.get();
            hierarchy.addFirst(found);
            current = found.supertypes().stream().findFirst()
                    .map(parent -> classes.find(parent.classDesc(), found.binaryName())).filter(classes::isOwn);
        }
        return hierarchy;
    }

    /** The visited classes are those around this one. */
    private boolean hasTests(CompiledClass type, Set<String> visited) {
        if (hierarchyOf(type).stream().flatMap(found -> found.methods().stream())
                .anyMatch(method -> roleOf(method).filter(Role::isTest).isPresent())) return true;
        Set<String> around = Stream.concat(visited.stream(), Stream.of(type.binaryName())).collect(Collectors.toSet());
        return nestedIn(type).stream().filter(nested -> !around.contains(nested.binaryName()))
                .anyMatch(nested -> hasTests(nested, around));
    }

    /** The nested classes of a class and its superclasses, in the order of the source. */
    private List<CompiledClass> nestedIn(CompiledClass type) {
        List<CompiledClass> nested = new ArrayList<>();
        for (CompiledClass declaring : hierarchyOf(type))
            own.stream().filter(found -> found.has(Nested.class)).filter(found ->
                            found.enclosing().filter(outer -> outer.binaryName().equals(declaring.binaryName())).isPresent())
                    .sorted(Comparator.comparing(positions::nameOf, Comparator.comparingInt(Position::line)
                            .thenComparingInt(Position::offset)))
                    .forEach(nested::add);
        return nested;
    }

    /** Every annotation must belong to a class whose tests run, or to a superclass of one. */
    private void rejectWithoutEffect() {
        for (CompiledClass type : own) {
            boolean used = usedClasses.contains(type.binaryName());
            if (type.has(Nested.class) && type.enclosing().isEmpty()) errors.add(type, "@Nested needs a class inside another one");
            else if (!used && usedExtensions.contains(type.binaryName())) {
                if (ON_CLASSES.stream().anyMatch(annotation -> annotation != EveryRun.class && type.has(annotation)))
                    errors.add(type, "an extension can have only the annotation @EveryRun");
            } else if (!used && ON_CLASSES.stream().anyMatch(type::has))
                errors.add(type, "the annotation has no effect, because no test uses the class"
                        + (type.isInner() && !type.has(Nested.class) ? "; a class inside another one needs @Nested" : ""));
            if (!scheduled.contains(type.binaryName()) && isConcreteWithTests(type)) {
                errors.add(type, withoutNested(type) + "; one that only others extend must be abstract");
                continue;
            }
            for (CompiledMethod method : type.methods())
                if (roleOf(method).isPresent() && !usedMethods.contains(MethodKey.of(method)))
                    errors.add(method, roleOf(method).get() + " has no effect here: the method must be in a class that is not"
                            + " abstract and is no interface, enum or record, or in a superclass of one, and a class inside"
                            + " another one needs @Nested");
        }
        for (CompiledClass type : classes.classesInMethodBodies())
            if (isConcreteWithTests(type)) errors.addWithoutPosition(withoutNested(type));
            else if (Stream.concat(ON_CLASSES.stream(), OBJECTS.stream()).anyMatch(type::has)
                    || type.methods().stream().anyMatch(TestReader::hasAnnotation))
                errors.addWithoutPosition("the annotations for tests in " + type.binaryName() + " have no effect, because the class"
                        + " is declared in a method");
    }

    private static boolean hasAnnotation(CompiledMethod method) {
        return roleOf(method).isPresent() || DETAILS.stream().anyMatch(method::has) || method.has(Provides.class);
    }

    /** Whether an object of the class would have tests, which can also be inherited or in a nested class. */
    private boolean isConcreteWithTests(CompiledClass type) {
        return type.isOrdinary() && !type.isAbstract() && hasTests(type, Set.of());
    }

    private static String withoutNested(CompiledClass type) {
        return "the tests of " + type.binaryName() + " do not run: a class inside another one needs @Nested, and cannot be in a"
                + " method";
    }

    /** Reads the classes with tests of one package, in which their generated classes are too. */
    private final class PackageReader {
        private final String packageName;
        private final TypeRules rules;
        private final SourceText source;
        private final ApplicationModelReader dependencies;
        private final JsonTypeReader jsonTypes;
        private final GeneratedSource codecSource;
        private final JsonGenerator json;

        PackageReader(String packageName) {
            this.packageName = packageName;
            this.rules = new TypeRules(packageName, classes);
            this.source = SourceText.withoutImports(packageName, classes);
            this.jsonTypes = new JsonTypeReader(classes, rules);
            this.dependencies = new ApplicationModelReader(rules, new ReferenceReader(classes, rules, errors),
                    new ConfigurationReader(classes, rules, positions, errors), jsonTypes, positions, errors);
            this.codecSource = new GeneratedSource(packageName, TestModel.CODECS, classes);
            this.json = new JsonGenerator(jsonTypes.records(), codecSource);
        }

        void addCodecs() {
            json.addClasses();
            if (!codecSource.isEmpty()) codecs.put(codecSource.binaryName(), codecSource.write("final"));
        }

        TestModel read(CompiledClass type) {
            String name = (packageName.equals(mainPackage) ? "" : packageName + ".") + type.simpleName();
            TestModel.Group group = group(type, name, new Outer(Optional.empty(), Set.of(), List.of()));
            return new TestModel(packageName, group);
        }

        /** Reads a class with tests, which is nested if there are classes around it. */
        private TestModel.Group group(CompiledClass type, String name, Outer outer) {
            List<CompiledClass> hierarchy = hierarchyOf(type);
            scheduled.add(type.binaryName());
            hierarchy.forEach(found -> usedClasses.add(found.binaryName()));
            boolean generic = !type.signature().typeParameters().isEmpty();
            if (generic) errors.add(type, "a class with tests must not have type parameters");
            Optional<String> disabled = hierarchy.reversed().stream().filter(found -> found.has(Disabled.class)).findFirst()
                    .map(found -> reasonOf(found)).or(outer::disabled);
            Set<String> knownExtensions = new HashSet<>(outer.extensions());
            List<TestModel.Created> extensions = new ArrayList<>();
            for (CompiledClass found : hierarchy)
                for (CompiledClass extension : extensionsOf(found))
                    if (knownExtensions.add(extension.binaryName())) extensions.add(extension(extension, found));

            List<CompiledMethod> methods = membersOf(type, hierarchy);
            List<CompiledMethod> before = with(Role.BEFORE, methods);
            List<CompiledMethod> after = with(Role.AFTER, methods).reversed();
            List<CompiledMethod> beforeAll = with(Role.BEFORE_ALL, methods);
            List<CompiledMethod> afterAll = with(Role.AFTER_ALL, methods).reversed();
            List<TestModel.Test> tests = methods.stream().filter(method -> roleOf(method).filter(Role::isTest).isPresent())
                    .map(method -> test(method, disabled)).toList();

            List<CompiledClass> around = Stream.concat(outer.classes().stream(), Stream.of(type)).toList();
            List<TestModel.Group> nested = new ArrayList<>();
            Set<String> aroundNames = around.stream().map(CompiledClass::binaryName).collect(Collectors.toSet());
            for (CompiledClass inner : nestedIn(type)) {
                if (aroundNames.contains(inner.binaryName())) {
                    errors.add(inner, "a nested class with tests must not extend a class around it");
                    continue;
                }
                usedClasses.add(inner.binaryName());
                if (!inner.isInner() || inner.isPrivate() || inner.isAbstract() || !inner.isOrdinary())
                    errors.add(inner, "a class with @Nested must be an inner class that is neither static nor private nor abstract");
                else if (!hasTests(inner, aroundNames)) errors.add(inner, "a class with @Nested needs a test");
                else if (!isHidden(inner, hierarchy))
                    nested.add(group(inner, name + "." + inner.simpleName(), new Outer(disabled, knownExtensions, around)));
            }
            TestModel.Created object = generic ? none(type) : created(type, !outer.classes().isEmpty());
            return new TestModel.Group(name, object, extensions, calls(beforeAll),
                    calls(afterAll), names(before), names(after), tests, nested);
        }

        /** A class with the same name in a subclass would be created instead of the nested one. */
        private boolean isHidden(CompiledClass inner, List<CompiledClass> hierarchy) {
            List<String> names = hierarchy.stream().map(CompiledClass::binaryName).toList();
            int declaring = names.indexOf(inner.enclosing().orElseThrow().binaryName());
            Optional<CompiledClass> hiding = own.stream().filter(found -> found.simpleName().equals(inner.simpleName())
                    && found.enclosing().filter(outer -> names.indexOf(outer.binaryName()) > declaring).isPresent()).findFirst();
            hiding.ifPresent(found -> errors.add(found, "the class hides " + inner.qualifiedName()
                    + ", which has tests, so it needs another name"));
            return hiding.isPresent();
        }

        private String reasonOf(CompiledClass type) {
            String reason = type.textOf(Disabled.class).orElseThrow();
            if (reason.isBlank()) errors.add(type, "@Disabled needs a reason");
            return reason;
        }

        private List<CompiledMethod> with(Role role, Collection<CompiledMethod> methods) {
            return methods.stream().filter(method -> method.has(role.annotation)).toList();
        }

        private List<String> names(List<CompiledMethod> methods) { return methods.stream().map(CompiledMethod::name).toList(); }

        private List<String> calls(List<CompiledMethod> methods) {
            return methods.stream().map(method -> source.nameOf(method.owner()) + "." + method.name() + "()").toList();
        }

        /**
         * The methods of a class and its superclasses with annotations for tests, those of the topmost class first. One that
         * overrides another takes its place.
         */
        private List<CompiledMethod> membersOf(CompiledClass type, List<CompiledClass> hierarchy) {
            List<CompiledMethod> members = new ArrayList<>();
            for (CompiledClass declaring : hierarchy)
                for (CompiledMethod method : declaring.methods()) {
                    int place = -1;
                    for (CompiledMethod overridden : List.copyOf(members)) {
                        if (!method.overrides(overridden)) continue;
                        Optional<Role> role = roleOf(overridden);
                        if (role.isPresent() && !role.equals(roleOf(method)))
                            errors.add(method, "the method overrides one with " + role.get() + ", so it needs the annotation too");
                        usedMethods.add(MethodKey.of(overridden));
                        if (role.isPresent() && place < 0) members.set(place = members.indexOf(overridden), method);
                        else members.remove(overridden);
                    }
                    if (place < 0) members.add(method);
                }
            List<CompiledMethod> annotated = members.stream().filter(method -> roleOf(method).isPresent()).toList();
            for (CompiledMethod method : annotated) {
                usedMethods.add(MethodKey.of(method));
                Optional<CompiledClass> elsewhere = hierarchy.stream().skip(hierarchy.indexOf(method.owner()))
                        .filter(found -> !found.packageName().equals(method.owner().packageName())).findFirst();
                if (!isCallable(method, elsewhere.isPresent())) errors.add(method, "the method must be public, because "
                        + elsewhere.orElse(type).qualifiedName() + " is in another package");
            }
            return annotated;
        }

        /**
         * Whether the generated class can call a method. A class in another package does not inherit one without a modifier, and
         * neither do its subclasses, so a call could reach another method.
         */
        private boolean isCallable(CompiledMethod method, boolean leavesThePackage) {
            if (!method.owner().packageName().equals(packageName))
                return method.isPublic() && (!method.isStatic() || rules.isAccessible(method.owner()));
            return method.isStatic() || method.isPublic() || method.isProtected() || !leavesThePackage;
        }

        private List<CompiledClass> extensionsOf(CompiledClass type) {
            return type.valueOf(With.class).stream().flatMap(value -> ((AnnotationValue.OfArray) value).values().stream())
                    .map(value -> classes.find(((AnnotationValue.OfClass) value).classSymbol(), type.binaryName())).toList();
        }

        private TestModel.Created extension(CompiledClass type, CompiledClass user) {
            hierarchyOf(type).forEach(found -> usedExtensions.add(found.binaryName()));
            if (!classes.isOwn(type) || type.isAbstract() || type.isInterface() || type.isEnum() || type.isInner()
                    || type.isGeneric() || !rules.isAccessible(type)) {
                errors.add(user, "the extension " + type.qualifiedName() + " must be a class of the tests that can be created: not"
                        + " private, abstract, inner or generic");
                return none(type);
            }
            return created(type, false);
        }

        private TestModel.Created none(CompiledClass type) { return new TestModel.Created(consumer(type, List.of()), "", List.of()); }

        private static ObjectModel consumer(CompiledClass type, List<DependencyModel> dependencies) {
            return ConstructedObject.of(type.binaryName(), type.binaryName(), List.of(), dependencies).model();
        }

        /** The constructor of an inner class gets the object around it as its first parameter. */
        private TestModel.Created created(CompiledClass type, boolean inner) {
            if (type.constructors().size() != 1) {
                errors.add(type, "the class must have exactly one constructor");
                return none(type);
            }
            CompiledMethod constructor = type.constructor();
            if (constructor.isPrivate()) {
                errors.add(constructor, "the constructor must not be private");
                return none(type);
            }
            if (inner) {
                if (constructor.file().methodTypeSymbol().parameterCount() > 1)
                    errors.add(type, "a nested class cannot receive objects; it can use those of the class around it");
                return new TestModel.Created(consumer(type, List.of()), type.simpleName(), List.of());
            }
            if (!constructor.signature().typeParameters().isEmpty()) {
                errors.add(constructor, "the constructor must not have type parameters");
                return none(type);
            }
            List<DependencyModel> found = new ArrayList<>();
            List<String> types = new ArrayList<>();
            for (CompiledParameter parameter : constructor.parameters()) {
                if (parameter.erasure().equals(ArgumentModel.Codec.TYPE)) {
                    errors.add(parameter, "a test cannot receive a JsonCodec");
                    continue;
                }
                DependencyModel dependency = dependencies.dependencyOf(parameter, TypeVariables.of(constructor));
                if (dependency == null) continue;
                found.add(dependency);
                types.add(source.nameOf(parameter.type(), type.binaryName()));
            }
            return new TestModel.Created(consumer(type, found), source.nameOf(type), types);
        }

        private TestModel.Test test(CompiledMethod method, Optional<String> disabledClass) {
            Optional<String> disabled = method.textOf(Disabled.class).or(() -> disabledClass);
            Optional<String> text = method.givenValueOf(Test.class).map(value -> ((AnnotationValue.OfString) value).stringValue())
                    .filter(given -> !given.isBlank());
            boolean converted = method.has(CasesFrom.class) || method.has(JsonCases.class);
            if (converted && !hasUsableParameter(method))
                return new TestModel.Test(method.name(), text, disabled, 0, Optional.empty(), new TestModel.Content.Once());
            return new TestModel.Test(method.name(), text, disabled, limitOf(method), converted
                    ? Optional.of(source.nameOf(method.signature().arguments().getFirst(), method.owner().binaryName()))
                    : Optional.empty(), contentOf(method));
        }

        private boolean hasUsableParameter(CompiledMethod method) {
            Signature type = method.signature().arguments().getFirst();
            if (!TypeRules.isConcrete(type)) errors.add(method, "the parameter of a test must not have a type variable");
            else if (!rules.isAccessible(type, method.owner().binaryName()))
                errors.add(method, "the generated class in the package " + packageName + " must be able to use the parameter type");
            else return true;
            return false;
        }

        private TestModel.Content contentOf(CompiledMethod method) {
            if (method.has(Tests.class)) return new TestModel.Content.AtRunTime();
            if (method.has(CasesFrom.class)) return fromMethod(method);
            if (method.has(JsonCases.class)) return fromFile(method);
            List<AnnotationValue> cases = method.valueOf(Case.class).map(List::of)
                    .or(() -> method.valueOf(Case.All.class).map(all -> ((AnnotationValue.OfArray) all).values().stream()
                            .map(value -> ((AnnotationValue.OfAnnotation) value).annotation().elements().getFirst().value()).toList()))
                    .orElse(List.of());
            return cases.isEmpty() ? new TestModel.Content.Once() : new TestModel.Content.Literals(cases.stream()
                    .map(value -> arguments(method, ((AnnotationValue.OfArray) value).values().stream()
                            .map(text -> ((AnnotationValue.OfString) text).stringValue()).toList())).toList());
        }

        private TestModel.Arguments arguments(CompiledMethod method, List<String> texts) {
            List<ClassDesc> types = method.file().methodTypeSymbol().parameterList();
            String user = method.owner().binaryName();
            if (texts.size() != types.size()) {
                errors.add(method, "a case has " + texts.size() + (texts.size() == 1 ? " value" : " values") + ", but the test has "
                        + types.size() + (types.size() == 1 ? " parameter" : " parameters"));
                return new TestModel.Arguments("", "");
            }
            List<String> values = new ArrayList<>();
            List<String> shown = new ArrayList<>();
            for (int index = 0; index < texts.size(); index++) {
                ClassDesc type = types.get(index);
                String text = texts.get(index);
                if (!source.canWrite(type, user) || !rules.isAccessible(type, user)) {
                    errors.add(method, "@Case cannot have values of " + TypeRules.binaryNameOf(type) + "; possible are String, char,"
                            + " boolean, numbers and enums that the generated class can use");
                    continue;
                }
                Optional<String> value = source.valueOf(text, type, user);
                if (value.isEmpty())
                    errors.add(method, JavaText.literal(text) + " is not a value of " + TypeRules.binaryNameOf(type));
                values.add(value.orElse(""));
                shown.add(type.equals(ConstantDescs.CD_String) ? JavaText.literal(text) : text);
            }
            return new TestModel.Arguments(String.join(", ", values), String.join(", ", shown));
        }

        private TestModel.Content fromMethod(CompiledMethod method) {
            String name = method.textOf(CasesFrom.class).orElseThrow();
            Optional<CompiledMethod> provider = hierarchyOf(method.owner()).reversed().stream()
                    .flatMap(type -> type.methods().stream()).filter(found -> found.name().equals(name)
                            && found.file().methodTypeSymbol().parameterCount() == 0).findFirst();
            if (provider.isEmpty() || !provider.get().isStatic() || provider.get().isPrivate()) {
                errors.add(method, method.owner().qualifiedName() + " needs a static method " + name
                        + " without parameters that is not private");
                return new TestModel.Content.Once();
            }
            CompiledClass owner = provider.get().owner();
            if (!owner.packageName().equals(packageName) && (!provider.get().isPublic() || !rules.isAccessible(owner))) {
                errors.add(provider.get(), "the method must be public, because a class in another package uses it");
                return new TestModel.Content.Once();
            }
            if (!(provider.get().signature().result() instanceof Signature.ClassTypeSig list)
                    || !list.classDesc().equals(ConstantDescs.CD_List) || list.typeArgs().size() != 1
                    || !(list.typeArgs().getFirst() instanceof Signature.TypeArg.Bounded element) || TypeRules.isWildcard(element)
                    || !TypeRules.isConcrete(list)) {
                errors.add(provider.get(), "a method with cases must return a List with the type of its elements");
                return new TestModel.Content.Once();
            }
            Signature.RefTypeSig wanted = SourceText.boxed(method.signature().arguments().getFirst());
            if (!accepts(wanted, element.boundType(), owner.binaryName())) {
                errors.add(method, "the parameter cannot receive the elements of " + name + ", which are "
                        + TypeRules.nameOf(element.boundType()));
                return new TestModel.Content.Once();
            }
            return new TestModel.Content.FromMethod(source.nameOf(owner) + "." + name + "()");
        }

        /** The compiler checks type arguments of different classes, and those of a type with a wildcard. */
        private boolean accepts(Signature.RefTypeSig wanted, Signature.RefTypeSig given, String user) {
            if (TypeRules.nameOf(wanted).equals(TypeRules.nameOf(given))) return true;
            ClassDesc wantedClass = TypeRules.erasureOf(wanted, TypeVariables.NONE);
            ClassDesc givenClass = TypeRules.erasureOf(given, TypeVariables.NONE);
            if (!wantedClass.equals(givenClass)) return rules.isSubtype(givenClass, wantedClass, user);
            return wanted instanceof Signature.ClassTypeSig type
                    && (type.typeArgs().isEmpty() || type.typeArgs().stream().anyMatch(TypeRules::isWildcard));
        }

        private TestModel.Content fromFile(CompiledMethod method) {
            String name = method.textOf(JsonCases.class).orElseThrow();
            String directory = method.owner().packageName().replace('.', '/');
            Optional<Path> file = name.contains("/") ? Optional.empty() : caseFiles.entrySet().stream()
                    .filter(found -> found.getValue().equals(directory + "/" + name)).map(Map.Entry::getKey).findFirst();
            if (file.isEmpty()) {
                errors.add(method, "there is no file " + name + " in src/test/resources/" + directory + "; its name must end in .json");
                return new TestModel.Content.Once();
            }
            Signature.RefTypeSig element = SourceText.boxed(method.signature().arguments().getFirst());
            Signature list = Signature.ClassTypeSig.of(ConstantDescs.CD_List, Signature.TypeArg.of(element));
            String user = method.owner().binaryName();
            try {
                String codec = TestModel.CODECS + "." + json.codec(jsonTypes.read(list, user));
                return new TestModel.Content.FromFile(new TestModel.CaseFile(file.get().toString(), caseFiles.get(file.get())),
                        source.nameOf(element, user), codec);
            } catch (JsonTypeReader.UnsupportedTypeException e) {
                errors.add(method, e.getMessage());
                return new TestModel.Content.Once();
            }
        }
    }
}
