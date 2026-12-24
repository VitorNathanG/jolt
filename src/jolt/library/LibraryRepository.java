package jolt.library;

import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.function.Consumer;
import jolt.library.LibraryFile.Entry;

/** A server with the directories of a Maven repository. */
public final class LibraryRepository {
    private static final URI CENTRAL = URI.create("https://repo.maven.apache.org/maven2/");

    private final URI address;
    private final Duration connectLimit;
    private final Duration readLimit;
    private final Consumer<String> log;

    /**
     * The address ends with a slash. The first limit is for a connection after its name was resolved, and the second for
     * each wait for data, not for a complete download.
     */
    public LibraryRepository(URI address, Duration connectLimit, Duration readLimit, Consumer<String> log) {
        this.address = address;
        this.connectLimit = connectLimit;
        this.readLimit = readLimit;
        this.log = log;
    }

    static LibraryRepository central(Consumer<String> log) {
        return new LibraryRepository(CENTRAL, Duration.ofSeconds(10), Duration.ofSeconds(30), log);
    }

    URI addressOf(Entry entry) {
        // A group can begin with dots, so its path is not resolved as a relative address.
        return URI.create(address + entry.group().replace('.', '/') + "/" + entry.artifact() + "/" + entry.version() + "/"
                + entry.jarName());
    }

    /** Writes the complete JAR to a file, or fails, also if the content is shorter than announced. Uses the proxy of the JVM. */
    void download(Entry entry, Path file) throws IOException {
        URI source = addressOf(entry);
        log.accept("downloading " + entry.name() + " from " + source);
        // The client in java.net.http has no limit for a body that stops.
        HttpURLConnection connection = (HttpURLConnection) source.toURL().openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(Math.toIntExact(connectLimit.toMillis()));
        connection.setReadTimeout(Math.toIntExact(readLimit.toMillis()));
        try (OutputStream content = Files.newOutputStream(file)) {
            int status = connection.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) throw new IOException("status " + status);
            connection.getInputStream().transferTo(content);
        } finally {
            connection.disconnect();
        }
    }
}
