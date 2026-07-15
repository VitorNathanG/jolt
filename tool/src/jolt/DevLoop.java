package jolt;

import jolt.api.HttpRequest;
import jolt.api.HttpResponse;
import jolt.spi.ModuleBootstrap;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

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
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executors;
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

    private static final long WATCH_INTERVAL_MS = 5;

    private final Path srcRoot;
    private final Path outRoot;
    private final Path tmpRoot;
    private final Path joltJar;
    private final Object lock = new Object();
    private final RuntimeApplication application = new RuntimeApplication();
    private HttpServer httpServer;

    private Map<String, SourceModule> modules = new TreeMap<>();
    private List<String> topo = List.of();
    private final Map<String, ModuleLoader> loaders = new HashMap<>();
    private final Map<String, Map<String, String>> apiHashes = new HashMap<>();
    private Map<Path, FileStamp> snapshot = Map.of();

    private record FileStamp(long modifiedNanos, long size) {}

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
        startHttpServer();
        watchLoop();
    }

    private void startHttpServer() throws IOException {
        String configured = System.getenv().getOrDefault("JOLT_HTTP_PORT", "8080");
        int port;
        try {
            port = Integer.parseInt(configured);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("invalid JOLT_HTTP_PORT: " + configured, e);
        }
        httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        httpServer.createContext("/", this::handleHttp);
        httpServer.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        httpServer.start();
        log("HTTP ready at http://127.0.0.1:" + httpServer.getAddress().getPort());
    }

    private void handleHttp(HttpExchange exchange) throws IOException {
        HttpResponse response;
        try {
            HttpRequest request = new HttpRequest(
                    exchange.getRequestMethod(),
                    exchange.getRequestURI().getPath(),
                    parseQuery(exchange.getRequestURI().getRawQuery()),
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            synchronized (lock) {
                response = application.dispatch(request);
            }
        } catch (Exception e) {
            log("HTTP request failed: " + e);
            response = HttpResponse.text(500, "internal server error\n");
        }

        byte[] body = response.body();
        exchange.getResponseHeaders().set("Content-Type", response.contentType());
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("X-Powered-By", "jolt");
        boolean head = exchange.getRequestMethod().equalsIgnoreCase("HEAD");
        exchange.sendResponseHeaders(response.status(), head ? -1 : body.length);
        if (!head) exchange.getResponseBody().write(body);
        exchange.close();
    }

    private static Map<String, String> parseQuery(String raw) {
        if (raw == null || raw.isEmpty()) return Map.of();
        Map<String, String> query = new LinkedHashMap<>();
        for (String pair : raw.split("&")) {
            String[] parts = pair.split("=", 2);
            String name = URLDecoder.decode(parts[0], StandardCharsets.UTF_8);
            String value = parts.length == 1 ? "" : URLDecoder.decode(parts[1], StandardCharsets.UTF_8);
            query.put(name, value);
        }
        return query;
    }

    // ------------------------------------------------------------------ graph

    private Map<String, SourceModule> scan() throws IOException { return SourceGraph.scan(srcRoot); }

    private void adoptGraph(Map<String, SourceModule> fresh) {
        this.topo = SourceGraph.topologicalOrder(fresh);
        this.modules = fresh;
    }

    private Set<String> closure(String module) { return SourceGraph.dependenciesOf(modules, module); }

    private Set<String> dependentsOf(Set<String> seeds) {
        return SourceGraph.dependentsOf(modules, seeds);
    }

    private String describeGraph() {
        return SourceGraph.describe(modules);
    }

    // ---------------------------------------------------------------- compile

    /** @return compile errors (empty on success) */
    private List<String> compile(SourceModule m, Path outDir, Map<String, Path> depOut) {
        JavaCompiler javac = javax.tools.ToolProvider.getSystemJavaCompiler();
        DiagnosticCollector<JavaFileObject> diags = new DiagnosticCollector<>();
        String cp = Stream.concat(Stream.of(joltJar), closure(m.name()).stream().map(depOut::get))
                .map(Path::toString)
                .collect(Collectors.joining(File.pathSeparator));
        try (var fm = javac.getStandardFileManager(diags, null, StandardCharsets.UTF_8)) {
            Files.createDirectories(outDir);
            var units = fm.getJavaFileObjectsFromPaths(m.sources());
            var opts = List.of("-cp", cp, "-d", outDir.toString(), "-nowarn",
                    "-processor", "jolt.processor.JoltProcessor", "-Ajolt.module=" + m.name());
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

    /** Build a module layer and invoke its compile-time-generated bootstrap. */
    private void buildLayer(String m) throws Exception {
        Map<String, ModuleLoader> deps = new HashMap<>();
        for (String imp : closure(m)) deps.put(imp, loaders.get(imp));
        ModuleLoader loader = new ModuleLoader(m, outRoot.resolve(m), deps, DevLoop.class.getClassLoader());
        for (Path f : classFiles(outRoot.resolve(m))) loader.loadClass(classNameOf(outRoot.resolve(m), f));
        loaders.put(m, loader);

        Class<?> generated = loader.loadClass(m + ".JoltModuleBootstrap");
        MethodHandle create = MethodHandles.publicLookup().findStatic(generated, "create",
                MethodType.methodType(ModuleBootstrap.class));
        ModuleBootstrap bootstrap;
        try {
            bootstrap = (ModuleBootstrap) create.invokeExact();
        } catch (Throwable e) {
            throw new IllegalStateException("cannot create generated bootstrap for " + m, e);
        }
        bootstrap.initialize(application.contextFor(m));
    }

    private void dropLayer(String m) {
        application.evict(m);
        loaders.remove(m);            // last strong refs to the layer's classes and instances
        apiHashes.remove(m);
    }

    private Map<String, Path> currentOutView() {
        Map<String, Path> v = new HashMap<>();
        for (String m : modules.keySet()) v.put(m, outRoot.resolve(m));
        return v;
    }

    // ----------------------------------------------------------------- reload

    private static final class ReloadProfile {
        String outcome = "reload";
        long scanNanos, compileNanos, hashNanos, applyNanos;
    }

    private record Tier1Attempt(boolean handled, Path staged, Map<String, String> hashes) {}

    private static double millis(long nanos) { return nanos / 1_000_000.0; }

    private void logProfile(ReloadProfile p, long started) {
        log(String.format(java.util.Locale.ROOT,
                "profile: %s scan=%.2fms compile=%.2fms api-hash=%.2fms apply=%.2fms total=%.2fms",
                p.outcome, millis(p.scanNanos), millis(p.compileNanos), millis(p.hashNanos),
                millis(p.applyNanos), millis(System.nanoTime() - started)));
    }

    private void onChange(Set<Path> changed) {
        long started = System.nanoTime();
        ReloadProfile profile = new ReloadProfile();
        synchronized (lock) {
            try {
                Map<String, SourceModule> fresh;
                long phase = System.nanoTime();
                try {
                    fresh = scan();
                    SourceGraph.topologicalOrder(fresh); // cycle check before adopting
                } catch (SourceGraph.CycleException e) {
                    profile.outcome = "cycle-rejected";
                    log("ERROR " + e.getMessage() + " — reload rejected, previous code keeps running");
                    return;
                } catch (IOException e) {
                    profile.outcome = "scan-error";
                    log("ERROR scanning sources: " + e);
                    return;
                } finally {
                    profile.scanNanos += System.nanoTime() - phase;
                }

                boolean graphSame = fresh.keySet().equals(modules.keySet())
                        && fresh.values().stream().allMatch(m -> m.imports().equals(modules.get(m.name()).imports()));
                adoptGraph(fresh);

                Set<String> changedMods = modules.values().stream()
                        .filter(m -> changed.stream().anyMatch(p -> p.startsWith(m.directory())))
                        .map(SourceModule::name)
                        .collect(Collectors.toCollection(TreeSet::new));
                if (changedMods.isEmpty()) { profile.outcome = "no-module-change"; return; }

                try {
                    if (changedMods.size() == 1 && graphSame) {
                        String changedModule = changedMods.iterator().next();
                        Tier1Attempt attempt = tryTier1(changedModule, profile);
                        if (attempt.handled()) return;
                        tier2(changedMods, profile,
                                Map.of(changedModule, attempt.staged()),
                                Map.of(changedModule, attempt.hashes()));
                    } else {
                        tier2(changedMods, profile, Map.of(), Map.of());
                    }
                } catch (Exception e) {
                    profile.outcome = "reload-error";
                    log("ERROR during reload: " + e);
                }
            } finally {
                logProfile(profile, started);
            }
        }
    }

    /** Compile once to classify the edit; Tier 2 reuses the staged output when needed. */
    private Tier1Attempt tryTier1(String m, ReloadProfile profile) throws Exception {
        Path staged = freshDir(tmpRoot.resolve(m + "-" + System.nanoTime()));
        long phase = System.nanoTime();
        List<String> errs = compile(modules.get(m), staged, currentOutView());
        profile.compileNanos += System.nanoTime() - phase;
        if (!errs.isEmpty()) {
            profile.outcome = "compile-error";
            errs.forEach(this::log);
            log("reload aborted — previous code keeps running");
            return new Tier1Attempt(true, null, Map.of());
        }
        phase = System.nanoTime();
        Map<String, String> fresh = apiHashesOf(staged);
        profile.hashNanos += System.nanoTime() - phase;
        if (!fresh.equals(apiHashes.get(m)))
            return new Tier1Attempt(false, staged, fresh);           // API changed -> Tier 2
        if (!Agent.available()) {
            log("body-only change but agent unavailable — falling back to tier 2");
            return new Tier1Attempt(false, staged, fresh);
        }

        phase = System.nanoTime();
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
        profile.applyNanos += System.nanoTime() - phase;
        profile.outcome = "tier-1";
        log("tier 1: hot-swapped " + defs.stream().map(d -> d.getDefinitionClass().getName()).sorted().toList()
                + " in-place (API unchanged) — nothing dropped, all instances and state survive");
        return new Tier1Attempt(true, null, Map.of());
    }

    private void tier2(Set<String> changedMods, ReloadProfile profile,
                       Map<String, Path> precompiled,
                       Map<String, Map<String, String>> precomputedHashes) throws Exception {
        Set<String> affected = new TreeSet<>(changedMods);
        affected.addAll(dependentsOf(changedMods));
        List<String> order = topo.stream().filter(affected::contains).toList();
        List<String> preserved = topo.stream().filter(m -> !affected.contains(m)).toList();

        // Stage: compile every affected module against survivors + already-staged deps.
        Map<String, Path> depView = currentOutView();
        Map<String, Path> staged = new LinkedHashMap<>();
        for (String m : order) {
            Path dir = precompiled.get(m);
            if (dir == null) {
                dir = freshDir(tmpRoot.resolve(m + "-" + System.nanoTime()));
                long phase = System.nanoTime();
                List<String> errs = compile(modules.get(m), dir, depView);
                profile.compileNanos += System.nanoTime() - phase;
                if (!errs.isEmpty()) {
                    profile.outcome = "compile-error";
                    errs.forEach(this::log);
                    log("reload aborted — previous code keeps running");
                    return;
                }
            }
            staged.put(m, dir);
            depView.put(m, dir);
        }

        // Commit: drop affected layers top-down, then rebuild bottom-up.
        long phase = System.nanoTime();
        long hashInApply = 0;
        for (String m : order.reversed()) dropLayer(m);
        for (String m : order) {
            replaceDir(outRoot.resolve(m), staged.get(m));
            long hashElapsed = 0;
            Map<String, String> knownHashes = precomputedHashes.get(m);
            if (knownHashes != null) {
                apiHashes.put(m, knownHashes);
            } else {
                long hashStarted = System.nanoTime();
                apiHashes.put(m, apiHashesOf(outRoot.resolve(m)));
                hashElapsed = System.nanoTime() - hashStarted;
            }
            profile.hashNanos += hashElapsed;
            hashInApply += hashElapsed;
            buildLayer(m);
        }
        profile.applyNanos += System.nanoTime() - phase - hashInApply;
        profile.outcome = "tier-2";
        log("tier 2: API change in " + changedMods + " — dropped=" + order + " (loaders, instances, state)"
                + ", preserved=" + preserved + (preserved.isEmpty() ? "" : " (their state survives untouched)"));
    }

    // --------------------------------------------------------------- watcher

    private void watchLoop() throws Exception {
        while (true) {
            Thread.sleep(WATCH_INTERVAL_MS);
            Map<Path, FileStamp> now = snapshotFiles();
            if (now.equals(snapshot)) continue;

            Set<Path> changed = new TreeSet<>(Comparator.comparing(Path::toString));
            for (var entry : now.entrySet())
                if (!entry.getValue().equals(snapshot.get(entry.getKey()))) changed.add(entry.getKey());
            for (Path gone : snapshot.keySet())
                if (!now.containsKey(gone)) changed.add(gone);
            snapshot = now;

            log("change detected: " + changed.stream().map(p -> srcRoot.relativize(p).toString()).toList());
            onChange(changed);
        }
    }

    private Map<Path, FileStamp> snapshotFiles() throws IOException {
        try (Stream<Path> files = Files.walk(srcRoot)) {
            return files.filter(p -> p.toString().endsWith(".java"))
                    .collect(Collectors.toMap(p -> p, p -> {
                        try {
                            return new FileStamp(
                                    Files.getLastModifiedTime(p).to(TimeUnit.NANOSECONDS), Files.size(p));
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    }));
        } catch (UncheckedIOException e) {
            throw e.getCause();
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
