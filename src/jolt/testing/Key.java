package jolt.testing;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Computes a digest of several parts. Each part has its length before it, so that no two sequences of parts look the same. */
final class Key {
    private final MessageDigest digest;

    /** Outputs of different kinds have different keys. */
    Key(String kind) {
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
        add(kind);
    }

    /** The bytes represent every text, also one with half of a surrogate pair. */
    Key add(String part) {
        ByteBuffer content = ByteBuffer.allocate(part.length() * Character.BYTES);
        content.asCharBuffer().put(part);
        return add(content.array());
    }

    Key add(byte[] part) {
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(0, part.length));
        digest.update(part);
        return this;
    }

    Key add(Iterable<String> parts) {
        int count = 0;
        for (String part : parts) {
            add(part);
            count++;
        }
        return add("parts " + count);
    }

    String value() { return HexFormat.of().formatHex(digest.digest()); }

    static String of(byte[] content) { return new Key("content").add(content).value(); }
}
