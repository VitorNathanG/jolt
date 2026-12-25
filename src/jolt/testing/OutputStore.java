package jolt.testing;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import jolt.compile.Directories;

/**
 * Directories with outputs, whose names end with the key of everything from which they were computed, and the last pass of each
 * module.
 * Only one process at a time uses a store.
 */
final class OutputStore implements AutoCloseable {
    private static final String DIGESTS = "digests";
    private static final String CONTENT = "content";

    /** A complete output. The digest covers the names and bytes of all files. */
    record Output(Path directory, String digest) {
        Path resolve(String name) { return directory.resolve(name); }
    }

    /** Writes an output to a new directory. Returns the errors that prevent it. */
    @FunctionalInterface
    interface Producer {
        List<String> writeTo(Path directory) throws IOException;
    }

    /** Writes an output that cannot have errors of the user. */
    @FunctionalInterface
    interface Writer {
        void writeTo(Path directory) throws IOException;
    }

    sealed interface Result {
        record Available(Output output) implements Result {}

        record Failed(List<String> errors) implements Result {}
    }

    /** The key with which all tests of a module passed, and their number. */
    record Pass(String key, int count) {}

    private final Path outputs;
    private final Path staging;
    private final Path passes;
    private final FileChannel channel;
    /** The keys of outputs. Their names can differ only in case from those on the disk. */
    private final Set<String> used = new HashSet<>();

    private OutputStore(Path directory, FileChannel channel) throws IOException {
        this.outputs = Files.createDirectories(directory.resolve("outputs"));
        this.passes = Files.createDirectories(directory.resolve("passes"));
        this.staging = Directories.recreate(directory.resolve("staging"));
        this.channel = channel;
    }

    /** Waits until no other process uses the store. */
    static OutputStore open(Path directory, Consumer<String> notes) throws IOException {
        Files.createDirectories(directory);
        FileChannel channel = FileChannel.open(directory.resolve("lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            if (channel.tryLock() == null) {
                notes.accept("waiting for another run of the tests");
                channel.lock();
            }
            return new OutputStore(directory, channel);
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
    }

    /**
     * Computes the output only if there is no undamaged one with the key. The name tells people what it is, and can have the one
     * of a module and a slash before it.
     */
    Result get(String name, String key, Producer producer) throws IOException {
        Path place = outputs.resolve(name + "-" + key);
        used.add(key);
        Optional<Output> known = read(place);
        if (known.isPresent()) return new Result.Available(known.get());
        Directories.delete(place);
        Path staged = Directories.recreate(staging.resolve(key));
        List<String> errors = producer.writeTo(Files.createDirectories(staged.resolve(CONTENT)));
        if (!errors.isEmpty()) return new Result.Failed(errors);
        Files.writeString(staged.resolve(DIGESTS), digestsOf(staged.resolve(CONTENT)));
        Files.createDirectories(place.getParent());
        Files.move(staged, place, StandardCopyOption.ATOMIC_MOVE);
        return new Result.Available(read(place).orElseThrow(() -> new IOException("the output changed while it was stored: " + place)));
    }

    /** Like {@link #get}, for an output that cannot have errors of the user. */
    Output available(String name, String key, Writer writer) throws IOException {
        Result result = get(name, key, directory -> {
            writer.writeTo(directory);
            return List.of();
        });
        return switch (result) {
            case Result.Available(Output output) -> output;
            case Result.Failed(List<String> errors) -> throw new IllegalStateException(String.join("\n", errors));
        };
    }

    /** Anything that cannot be read is damaged, and is computed again. */
    private static Optional<Output> read(Path place) {
        try {
            String expected = textOf(place.resolve(DIGESTS));
            Path content = place.resolve(CONTENT);
            return Files.isDirectory(content) && expected.equals(digestsOf(content))
                    ? Optional.of(new Output(content, new Key("output").add(expected).value())) : Optional.empty();
        } catch (IOException | UncheckedIOException e) {
            return Optional.empty();
        }
    }

    /** Unlike the methods of Files, this replaces bytes that are no text. */
    private static String textOf(Path file) throws IOException { return new String(Files.readAllBytes(file), StandardCharsets.UTF_8); }

    private static String digestsOf(Path content) throws IOException {
        SortedMap<String, String> digests = new TreeMap<>();
        try (Stream<Path> files = Files.walk(content)) {
            for (Path file : files.filter(Files::isRegularFile).toList())
                digests.put(content.relativize(file).toString(), Key.of(Files.readAllBytes(file)));
        }
        return digests.entrySet().stream().map(entry -> entry.getValue() + " " + entry.getKey() + "\n")
                .collect(Collectors.joining());
    }

    Optional<Pass> passOf(String module) {
        try {
            List<String> lines = textOf(fileOf(module)).lines().toList();
            return lines.size() == 2 ? Optional.of(new Pass(lines.get(0), Integer.parseInt(lines.get(1)))) : Optional.empty();
        } catch (IOException | NumberFormatException e) {
            return Optional.empty();
        }
    }

    void deletePass(String module) throws IOException { Files.deleteIfExists(fileOf(module)); }

    /** Can be called by several threads for different modules. */
    void storePass(String module, Pass pass) throws IOException {
        Path file = fileOf(module);
        Path staged = staging.resolve(file.getFileName());
        Files.write(staged, List.of(pass.key(), String.valueOf(pass.count())));
        Files.move(staged, file, StandardCopyOption.ATOMIC_MOVE);
    }

    /** The names of two modules can be equal for the file system. */
    private Path fileOf(String module) { return passes.resolve(new Key("pass").add(module).value()); }

    /** A directory for files that no later run needs. */
    Path temporary(String name) throws IOException { return Files.createDirectories(staging.resolve(name)); }

    /** Deletes the outputs that this run did not ask for, and the passes of all modules but the given ones. */
    void deleteUnused(Set<String> modules) throws IOException {
        Set<Path> kept = modules.stream().map(this::fileOf).collect(Collectors.toSet());
        for (Path pass : entriesOf(passes)) if (!kept.contains(pass)) Directories.delete(pass);
        for (Path entry : entriesOf(outputs)) {
            if (isUsed(entry)) continue;
            // It can be the directory of a module.
            if (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS))
                for (Path output : entriesOf(entry)) if (!isUsed(output)) Directories.delete(output);
            if (!Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS) || entriesOf(entry).isEmpty()) Files.delete(entry);
        }
    }

    private boolean isUsed(Path output) {
        String name = output.getFileName().toString();
        return used.contains(name.substring(name.lastIndexOf('-') + 1));
    }

    private static List<Path> entriesOf(Path directory) throws IOException {
        try (Stream<Path> entries = Files.list(directory)) {
            return entries.toList();
        }
    }

    @Override
    public void close() throws IOException {
        // Closing the channel also releases the lock.
        try (channel) {
            Directories.delete(staging);
        }
    }
}
