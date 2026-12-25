package jolt.source;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * A file that a module reads at run time, with the digest of its content, which is not kept. Two are equal if they have the same path,
 * name and digest.
 */
public final class ResourceFile {
    /** A file that changed shortly before it was read can change again without another stamp. */
    private static final long SETTLED_MILLIS = TimeUnit.SECONDS.toMillis(1);

    private final String name;
    private final Path path;
    private final String digest;
    private final FileStamp stamp;
    /** Whether an equal stamp proves an equal content. */
    private final boolean settled;

    private ResourceFile(String name, Path path, String digest, FileStamp stamp, boolean settled) {
        this.name = name;
        this.path = path;
        this.digest = digest;
        this.stamp = stamp;
        this.settled = settled;
    }

    /** Takes over a known file with an equal stamp without reading it. The name is that for lookups. */
    static ResourceFile read(String name, Path path, Map<Path, ResourceFile> known) throws IOException {
        long now = System.currentTimeMillis();
        FileStamp stamp = FileStamp.of(path);
        ResourceFile previous = known.get(path);
        if (previous != null && previous.settled && previous.stamp.equals(stamp)) return previous;
        String digest = copy(path, OutputStream.nullOutputStream());
        return new ResourceFile(name, path, digest, stamp, now - stamp.changed().toMillis() >= SETTLED_MILLIS);
    }

    /** The path from the directory with the resource files, with slashes. */
    public String name() { return name; }
    public Path path() { return path; }
    public String digest() { return digest; }

    /** The path from the directory with the resource files, also if the locale cannot represent the name. */
    public Path relativePath() {
        int count = path.getNameCount();
        return path.subpath(count - name.split("/").length, count);
    }

    /** Writes the content that was read. Fails if the file has another one now, after writing that. */
    public void copyTo(OutputStream target) throws IOException {
        String copied;
        try {
            copied = copy(path, target);
        } catch (IOException e) {
            // The target can have failed too, but not because of this file.
            if (Files.isRegularFile(path)) throw e;
            throw new ChangedFileException(path);
        }
        if (!copied.equals(digest)) throw new ChangedFileException(path);
    }

    private static String copy(Path file, OutputStream target) throws IOException {
        MessageDigest digest = sha256();
        try (InputStream content = Files.newInputStream(file)) {
            content.transferTo(new DigestOutputStream(target, digest));
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof ResourceFile file && path.equals(file.path) && name.equals(file.name) && digest.equals(file.digest);
    }

    @Override public int hashCode() { return Objects.hash(path, digest); }
    @Override public String toString() { return path.toString(); }
}
