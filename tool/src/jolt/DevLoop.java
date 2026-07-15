package jolt;

import jolt.api.Component;
import jolt.api.Registry;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.lang.instrument.ClassDefinition;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Jolt dev loop — demo of DAG-scoped drop-and-rebuild reloading.
 *
 * Model (single-pass-Java-subset semantics, approximated at module
 * granularity with javac as the backend):
 *
 *   - a module = a top-level source directory = a Java package
 *   - imports between modules must form a DAG (cycles are compile errors)
 *   - each module compiles against ONLY its (transitive) imports, in
 *     topological order — declare-before-use across modules
 *   - each compiled class gets an api_hash (signatures via javap) and its
 *     raw bytes; edits are classified:
 *
 *       Tier 1  body-only change   -> Instrumentation.redefineClasses,
 *                                     nothing dropped, all instances survive
 *       Tier 2  API change         -> drop the module + transitive
 *                                     dependents (loaders, instances,
 *                                     registry entries), rebuild top-down;
 *                                     everything below the change survives
 *       reject  dependency cycle   -> reload aborted, old code keeps running
 */
public final class DevLoop {

    private record Module(String name, Path dir, List<Path> sources, Set<String> imports) {}

    private static final Pattern IMPORT = Pattern.compile("^\\s*import\\s+([A-Za-z_][A-Za-z0-9_]*)\\.");
    private static final long TICK_MS = 500, POLL_MS = 250, DEBOUNCE_MS = 250;

    private final Path srcRoot;
    private final Path outRoot;
    private final Path tmpRoot;
    private final Path joltJar;
    private final Object lock = new Object();
    private final Registry registry = new Registry();

    private Map<String, Module> modules = new TreeMap<>();
    private List<String> topo = List.of();
    private final Map<String, ModuleLoader> loaders = new HashMap<>();
    private final Map<String, Component> components = new HashMap<>();
    private final Map<String, Map<String, String>> apiHashes = new HashMap<>();
    private Map<Path, Long> snapshot = Map.of();

    public static void main(String[] args) throws Exception {
        Path src = Path.of(args.length > 0 ? args[0] : "app-src").toAbsolutePath().normalize();
        if (!Files.isDirectory(src)) {
            System.err.println("source root not found: " + src);
            System.exit(2);
        }
        new DevLoop(src).run();
    }

    private DevLoop(Path srcRoot) throws Exception {
        this.srcRoot = srcRoot;
        Path work = Path.of("work").toAbsolutePath();
        this.outRoot = Files.createDirectories(work.resolve("out"));
        this.tmpRoot = Files.createDirectories(work.resolve("tmp"));
        this.joltJar = Path.of(DevLoop.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    private void run() throws Exception {
        log("jolt dev loop — Java " + System.getProperty("java.version")
                + " (" + System.getProperty("java.vm.name") + ")");
        log("watching " + srcRoot);
        log("tier-1 hot swap: " + (Agent.available() ? "enabled" : "UNAVAILABLE (run with -javaagent:jolt.jar)"));

        synchronized (lock) {
            adoptGraph(scan());                        // throws CycleException at startup
            log("module DAG: " + describeGraph());
            for (String m : topo) {
                List<String> errs = compile(modules.get(m), freshDir(outRoot.resolve(m)), currentOutView());
                if (!errs.isEmpty()) { errs.forEach(this::log); System.exit(1); }
                apiHashes.put(m, apiHashesOf(outRoot.resolve(m)));
                buildLayer(m);
            }
            log("initial build complete — layers (bottom→top): " + topo);
        }
        snapshot = snapshotFiles();

        Thread ticker = new Thread(this::tickLoop, "jolt-ticker");
        ticker.setDaemon(true);
        ticker.start();

        watchLoop();
    }

    // ------------------------------------------------------------------ graph

    private static final class CycleException extends RuntimeException {
        CycleException(String msg) { super(msg); }
    }

    private Map<String, Module> scan() throws IOException {
        Map<String, Module> found = new TreeMap<>();
        try (Stream<Path> dirs = Files.list(srcRoot)) {
            for (Path d : dirs.filter(Files::isDirectory).sorted().toList()) {
                List<Path> sources;
                try (Stream<Path> w = Files.walk(d)) {
                    sources = w.filter(p -> p.toString().endsWith(".java")).sorted().toList();
                }
                if (!sources.isEmpty())
                    found.put(d.getFileName().toString(),
                            new Module(d.getFileName().toString(), d, sources, new TreeSet<>()));
            }
        }
        for (Module m : found.values())
            for (Path s : m.sources())
                for (String line : Files.readAllLines(s, StandardCharsets.UTF_8)) {
                    Matcher mt = IMPORT.matcher(line);
                    if (mt.find()) {
                        String dep = mt.group(1);
                        if (found.containsKey(dep) && !dep.equals(m.name())) m.imports().add(dep);
                    }
                }
        return found;
    }

    /** Topological order (dependencies first); throws CycleException on a cycle. */
    private static List<String> topoSort(Map<String, Module> mods) {
        Map<String, Integer> state = new HashMap<>();   // 1 = visiting, 2 = done
        List<String> order = new ArrayList<>();
        Deque<String> path = new ArrayDeque<>();
        for (String m : mods.keySet()) dfs(m, mods, state, order, path);
        return List.copyOf(order);
    }

    private static void dfs(String m, Map<String, Module> mods, Map<String, Integer> state,
                            List<String> order, Deque<String> path) {
        Integer st = state.get(m);
        if (st != null && st == 2) return;
        if (st != null && st == 1) {
            List<String> p = new ArrayList<>(path);
            p = p.subList(p.indexOf(m), p.size());
            throw new CycleException("dependency cycle: " + String.join(" -> ", p) + " -> " + m);
        }
        state.put(m, 1);
        path.addLast(m);
        for (String d : new TreeSet<>(mods.get(m).imports())) dfs(d, mods, state, order, path);
        path.removeLast();
        state.put(m, 2);
        order.add(m);
    }

    private void adoptGraph(Map<String, Module> fresh) {
        this.topo = topoSort(fresh);   // throws before mutating on cycle
        this.modules = fresh;
    }

    private Set<String> closure(String module) {
        Set<String> out = new LinkedHashSet<>();
        Deque<String> stack = new ArrayDeque<>(modules.get(module).imports());
        while (!stack.isEmpty()) {
            String d = stack.pop();
            if (out.add(d)) stack.addAll(modules.get(d).imports());
        }
        return out;
    }

    private Set<String> dependentsOf(Set<String> seeds) {
        Set<String> out = new TreeSet<>();
        boolean grew = true;
        while (grew) {
            grew = false;
            for (Module m : modules.values())
                if (!seeds.contains(m.name()) && !out.contains(m.name()))
                    for (String imp : m.imports())
                        if (seeds.contains(imp) || out.contains(imp)) {
                            out.add(m.name());
                            grew = true;
                            break;
                        }
        }
        return out;
    }

    private String describeGraph() {
        return modules.values().stream()
                .map(m -> m.name() + (m.imports().isEmpty() ? "" : " -> " + m.imports()))
                .collect(Collectors.joining(", "));
    }

    // ---------------------------------------------------------------- compile

    /** @return compile errors (empty on success) */
    private List<String> compile(Module m, Path outDir, Map<String, Path> depOut) {
        JavaCompiler javac = javax.tools.ToolProvider.getSystemJavaCompiler();
        DiagnosticCollector<JavaFileObject> diags = new DiagnosticCollector<>();
        String cp = Stream.concat(Stream.of(joltJar), closure(m.name()).stream().map(depOut::get))
                .map(Path::toString)
                .collect(Collectors.joining(File.pathSeparator));
        try (var fm = javac.getStandardFileManager(diags, null, StandardCharsets.UTF_8)) {
            Files.createDirectories(outDir);
            var units = fm.getJavaFileObjectsFromPaths(m.sources());
            var opts = List.of("-cp", cp, "-d", outDir.toString(), "-proc:none", "-nowarn");
            boolean ok = javac.getTask(null, fm, diags, opts, null, units).call();
            if (ok) return List.of();
            return diags.getDiagnostics().stream()
                    .filter(d -> d.getKind() == Diagnostic.Kind.ERROR)
                    .map(d -> "compile error [" + m.name() + "] " + d)
                    .toList();
        } catch (IOException e) {
            return List.of("compile error [" + m.name() + "] " + e);
        }
    }

    /** api_hash per class: SHA-256 of the javap member-signature listing. */
    private Map<String, String> apiHashesOf(Path outDir) throws IOException {
        var javap = java.util.spi.ToolProvider.findFirst("javap").orElseThrow();
        Map<String, String> hashes = new TreeMap<>();
        for (Path f : classFiles(outDir)) {
            StringWriter out = new StringWriter(), err = new StringWriter();
            javap.run(new PrintWriter(out), new PrintWriter(err), "-p", f.toString());
            String api = out.toString().lines()
                    .filter(l -> !l.startsWith("Compiled from"))
                    .collect(Collectors.joining("\n"));
            hashes.put(classNameOf(outDir, f), sha256(api));
        }
        return hashes;
    }

    private static List<Path> classFiles(Path outDir) throws IOException {
        try (Stream<Path> w = Files.walk(outDir)) {
            return w.filter(p -> p.toString().endsWith(".class")).sorted().toList();
        }
    }

    private static String classNameOf(Path outDir, Path classFile) {
        String rel = outDir.relativize(classFile).toString();
        return rel.substring(0, rel.length() - ".class".length()).replace(File.separatorChar, '.');
    }

    private static String sha256(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ----------------------------------------------------------------- layers

    /** Build the classloader layer for module m and instantiate its component. */
    private void buildLayer(String m) throws Exception {
        Map<String, ModuleLoader> deps = new HashMap<>();
        for (String imp : closure(m)) deps.put(imp, loaders.get(imp));
        ModuleLoader loader = new ModuleLoader(m, outRoot.resolve(m), deps, DevLoop.class.getClassLoader());
        for (Path f : classFiles(outRoot.resolve(m))) loader.loadClass(classNameOf(outRoot.resolve(m), f));
        loaders.put(m, loader);

        Class<?> main;
        try {
            main = loader.loadClass(m + ".Main");
        } catch (ClassNotFoundException e) {
            return; // pure library module, no component
        }
        if (!Component.class.isAssignableFrom(main)) return;
        Component c = (Component) main.getDeclaredConstructor().newInstance();
        components.put(m, c);
        registry.put(m, c);
        c.init(registry);
    }

    private void dropLayer(String m) {
        registry.evict(m);            // rendezvous-point eviction: survivors can no longer reach it
        components.remove(m);
        loaders.remove(m);            // last strong refs to the layer's classes and instances
        apiHashes.remove(m);
    }

    private Map<String, Path> currentOutView() {
        Map<String, Path> v = new HashMap<>();
        for (String m : modules.keySet()) v.put(m, outRoot.resolve(m));
        return v;
    }

    // ----------------------------------------------------------------- reload

    private void onChange(Set<Path> changed) {
        synchronized (lock) {
            Map<String, Module> fresh;
            try {
                fresh = scan();
                topoSort(fresh);                       // cycle check before adopting
            } catch (CycleException e) {
                log("ERROR " + e.getMessage() + " — reload rejected, previous code keeps running");
                return;
            } catch (IOException e) {
                log("ERROR scanning sources: " + e);
                return;
            }

            boolean graphSame = fresh.keySet().equals(modules.keySet())
                    && fresh.values().stream().allMatch(m -> m.imports().equals(modules.get(m.name()).imports()));
            adoptGraph(fresh);

            Set<String> changedMods = modules.values().stream()
                    .filter(m -> changed.stream().anyMatch(p -> p.startsWith(m.dir())))
                    .map(Module::name)
                    .collect(Collectors.toCollection(TreeSet::new));
            if (changedMods.isEmpty()) return;

            try {
                if (changedMods.size() == 1 && graphSame && tryTier1(changedMods.iterator().next())) return;
                tier2(changedMods);
            } catch (Exception e) {
                log("ERROR during reload: " + e);
            }
        }
    }

    /** @return true if the change was fully handled (hot-swapped, or aborted on compile error). */
    private boolean tryTier1(String m) throws Exception {
        Path staged = freshDir(tmpRoot.resolve(m + "-" + System.nanoTime()));
        List<String> errs = compile(modules.get(m), staged, currentOutView());
        if (!errs.isEmpty()) {
            errs.forEach(this::log);
            log("reload aborted — previous code keeps running");
            return true;
        }
        Map<String, String> fresh = apiHashesOf(staged);
        if (!fresh.equals(apiHashes.get(m))) return false;           // API changed -> Tier 2
        if (!Agent.available()) {
            log("body-only change but agent unavailable — falling back to tier 2");
            return false;
        }

        ModuleLoader loader = loaders.get(m);
        List<ClassDefinition> defs = new ArrayList<>();
        for (Path f : classFiles(staged)) {
            String name = classNameOf(staged, f);
            byte[] neu = Files.readAllBytes(f);
            byte[] old = Files.readAllBytes(outRoot.resolve(m).resolve(staged.relativize(f)));
            if (!java.util.Arrays.equals(neu, old)) defs.add(new ClassDefinition(loader.loaded(name), neu));
        }
        if (!defs.isEmpty()) Agent.redefine(defs);
        replaceDir(outRoot.resolve(m), staged);
        log("tier 1: hot-swapped " + defs.stream().map(d -> d.getDefinitionClass().getName()).sorted().toList()
                + " in-place (API unchanged) — nothing dropped, all instances and state survive");
        return true;
    }

    private void tier2(Set<String> changedMods) throws Exception {
        Set<String> affected = new TreeSet<>(changedMods);
        affected.addAll(dependentsOf(changedMods));
        List<String> order = topo.stream().filter(affected::contains).toList();
        List<String> preserved = topo.stream().filter(m -> !affected.contains(m)).toList();

        // Stage: compile every affected module against survivors + already-staged deps.
        Map<String, Path> depView = currentOutView();
        Map<String, Path> staged = new LinkedHashMap<>();
        for (String m : order) {
            Path dir = freshDir(tmpRoot.resolve(m + "-" + System.nanoTime()));
            List<String> errs = compile(modules.get(m), dir, depView);
            if (!errs.isEmpty()) {
                errs.forEach(this::log);
                log("reload aborted — previous code keeps running");
                return;
            }
            staged.put(m, dir);
            depView.put(m, dir);
        }

        // Commit: drop affected layers top-down, then rebuild bottom-up.
        for (String m : order.reversed()) dropLayer(m);
        for (String m : order) {
            replaceDir(outRoot.resolve(m), staged.get(m));
            apiHashes.put(m, apiHashesOf(outRoot.resolve(m)));
            buildLayer(m);
        }
        log("tier 2: API change in " + changedMods + " — dropped=" + order + " (loaders, instances, state)"
                + ", preserved=" + preserved + (preserved.isEmpty() ? "" : " (their state survives untouched)"));
    }

    // -------------------------------------------------------------- run loops

    private void tickLoop() {
        while (true) {
            try {
                Thread.sleep(TICK_MS);
                String line = null;
                synchronized (lock) {
                    if (!topo.isEmpty()) {
                        Component top = components.get(topo.getLast());
                        if (top != null) line = top.tick(registry);
                    }
                }
                if (line != null) System.out.println(line);
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                log("tick failed: " + e);
            }
        }
    }

    private void watchLoop() throws Exception {
        while (true) {
            Thread.sleep(POLL_MS);
            Map<Path, Long> now = snapshotFiles();
            if (now.equals(snapshot)) continue;
            Thread.sleep(DEBOUNCE_MS);                 // let editors finish writing
            now = snapshotFiles();
            Set<Path> changed = new TreeSet<>(Comparator.comparing(Path::toString));
            for (var e : now.entrySet())
                if (!e.getValue().equals(snapshot.get(e.getKey()))) changed.add(e.getKey());
            for (Path gone : snapshot.keySet())
                if (!now.containsKey(gone)) changed.add(gone);
            snapshot = now;
            log("change detected: " + changed.stream().map(p -> srcRoot.relativize(p).toString()).toList());
            onChange(changed);
        }
    }

    private Map<Path, Long> snapshotFiles() throws IOException {
        try (Stream<Path> w = Files.walk(srcRoot)) {
            return w.filter(p -> p.toString().endsWith(".java"))
                    .collect(Collectors.toMap(p -> p, p -> {
                        try {
                            return Files.getLastModifiedTime(p).toMillis() * 31 + Files.size(p);
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    }));
        }
    }

    // ------------------------------------------------------------------ files

    private static Path freshDir(Path dir) throws IOException {
        deleteRecursively(dir);
        return Files.createDirectories(dir);
    }

    private static void replaceDir(Path target, Path source) throws IOException {
        deleteRecursively(target);
        Files.createDirectories(target.getParent());
        Files.move(source, target);
    }

    private static void deleteRecursively(Path p) throws IOException {
        if (!Files.exists(p)) return;
        try (Stream<Path> w = Files.walk(p)) {
            for (Path f : w.sorted(Comparator.reverseOrder()).toList()) Files.delete(f);
        }
    }

    private void log(String msg) { System.out.println("[jolt] " + msg); }
}
