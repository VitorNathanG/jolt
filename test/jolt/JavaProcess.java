package jolt;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import jolt.release.ReleaseBuild;

/** A Java process, which ends at the latest when it is closed or this JVM is terminated. */
final class JavaProcess implements AutoCloseable {
    private static final long LIMIT_SECONDS = 20;
    /** Guarded by the lock of the class, like the flag. */
    private static final Set<Process> RUNNING = new HashSet<>();
    private static boolean terminated;

    static { Runtime.getRuntime().addShutdownHook(new Thread(JavaProcess::endAll)); }

    private final Process process;
    private final Path output;
    private final Path errors;

    private JavaProcess(Process process, Path output, Path errors) {
        this.process = process;
        this.output = output;
        this.errors = errors;
    }

    /** Tests continue while the JVM shuts down, so none may start a process afterwards. */
    private static synchronized void endAll() {
        terminated = true;
        RUNNING.forEach(Process::destroyForcibly);
    }

    private static synchronized Process start(ProcessBuilder builder) throws IOException {
        if (terminated) throw new IllegalStateException("the test run was terminated");
        Process process = builder.start();
        RUNNING.add(process);
        return process;
    }

    private static synchronized void forget(Process process) { RUNNING.remove(process); }

    /** Starts java in a directory, with a value for JOLT_HTTP_PORT. */
    static JavaProcess start(Path directory, String port, List<String> arguments) throws IOException {
        return start(directory, Map.of("JOLT_HTTP_PORT", port), arguments);
    }

    /** Starts java in a directory, with the variables of this process except the settings of Jolt, and the given ones. */
    static JavaProcess start(Path directory, Map<String, String> variables, List<String> arguments) throws IOException {
        Path logs = Files.createTempDirectory("jolt-process-");
        Path output = Files.createFile(logs.resolve("output.txt"));
        Path errors = Files.createFile(logs.resolve("errors.txt"));
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8"));
        command.addAll(arguments);
        ProcessBuilder builder = new ProcessBuilder(command)
                .directory(directory.toFile()).redirectOutput(output.toFile()).redirectError(errors.toFile());
        builder.environment().keySet().removeIf(name -> name.startsWith("JOLT_"));
        // Java reports the use of these on the error output.
        builder.environment().keySet().removeAll(List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"));
        // The JVM decodes variables and arguments with the encoding of the locale.
        builder.environment().put("LC_ALL", System.getProperty("os.name").startsWith("Mac") ? "en_US.UTF-8" : "C.UTF-8");
        builder.environment().putAll(variables);
        return new JavaProcess(start(builder), output, errors);
    }

    /** Writes the sources to a directory and starts them as a release or in development. */
    static JavaProcess startApplication(Path directory, boolean release, Map<String, String> sources,
                                        Map<String, String> variables, String... options) throws Exception {
        List<String> arguments = new ArrayList<>(List.of(options));
        arguments.addAll(release ? List.of("-jar", build(directory, sources).toString())
                : List.of("-cp", framework().toString(), "jolt.DevLoop", writeSources(directory, sources).toString()));
        return start(directory, variables, arguments);
    }

    /** Writes the sources to a directory and returns the release that it builds from them there. */
    static Path build(Path directory, Map<String, String> sources) throws Exception {
        Path jar = directory.resolve("app.jar");
        new ReleaseBuild(framework(), _ -> {}).build(writeSources(directory, sources).toString(), jar.toString());
        return jar;
    }

    /** Returns the source root. */
    static Path writeSources(Path directory, Map<String, String> sources) throws IOException {
        Path root = directory.resolve("source");
        for (var source : sources.entrySet()) {
            Path path = root.resolve(source.getKey());
            Files.createDirectories(path.getParent());
            Files.writeString(path, source.getValue());
        }
        return root;
    }

    static Path framework() throws URISyntaxException {
        return Path.of(DevLoop.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    void await(String text) throws InterruptedException { awaitCount(text, 1); }

    void awaitCount(String text, int count) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LIMIT_SECONDS);
        while (log().split(Pattern.quote(text), -1).length <= count) {
            if (!process.isAlive() || System.nanoTime() > deadline) fail("no \"" + text + "\" in\n" + log());
            Thread.sleep(10);
        }
    }

    /** Sends SIGTERM. */
    void terminate() { process.destroy(); }

    /** Waits for the end of the process. */
    int status() throws InterruptedException {
        assertTrue(process.waitFor(LIMIT_SECONDS, TimeUnit.SECONDS), () -> "still running\n" + log());
        return process.exitValue();
    }

    String output() { return read(output); }

    String errors() { return read(errors); }

    String log() { return output() + errors(); }

    /** A request to the HTTP host of the process, which must have reported its address. */
    HttpRequest.Builder request(String path) {
        String address = output().lines().filter(line -> line.contains("HTTP ready at ")).findFirst().orElseThrow()
                .replaceFirst(".*HTTP ready at ", "");
        return HttpRequest.newBuilder(URI.create(address + path)).timeout(Duration.ofSeconds(LIMIT_SECONDS));
    }

    String get(HttpClient client, String path) throws IOException, InterruptedException {
        return client.send(request(path).build(), BodyHandlers.ofString()).body();
    }

    @Override
    public void close() throws IOException {
        process.destroyForcibly().onExit().join();
        forget(process);
        Files.delete(output);
        Files.delete(errors);
        Files.delete(output.getParent());
    }

    private static String read(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }
}
