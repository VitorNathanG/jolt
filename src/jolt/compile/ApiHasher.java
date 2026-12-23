package jolt.compile;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/** Calculates a stable public/private member-signature hash for compiled classes. */
public final class ApiHasher {
    private final java.util.spi.ToolProvider javap = java.util.spi.ToolProvider.findFirst("javap")
            .orElseThrow(() -> new IllegalStateException("Jolt requires the JDK javap tool"));

    public Map<String, String> hashesUnder(Path outputDirectory) throws IOException {
        Map<String, String> hashes = new TreeMap<>();
        for (Path classFile : CompiledClasses.under(outputDirectory)) {
            StringWriter standardOutput = new StringWriter();
            StringWriter errorOutput = new StringWriter();
            int result = javap.run(new PrintWriter(standardOutput), new PrintWriter(errorOutput),
                    "-p", classFile.toString());
            if (result != 0) throw new IOException("javap failed for " + classFile + ": " + errorOutput);
            String signatures = standardOutput.toString().lines()
                    .filter(line -> !line.startsWith("Compiled from"))
                    .collect(Collectors.joining("\n"));
            hashes.put(CompiledClasses.binaryName(outputDirectory, classFile), sha256(signatures));
        }
        return Map.copyOf(hashes);
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
