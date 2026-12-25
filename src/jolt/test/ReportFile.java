package jolt.test;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Writes a line for each report to a file, which another process reads. The line also survives a process that is ended. */
public final class ReportFile implements Report {
    /** A line of the file. */
    public sealed interface Line {
        record Stage(String description, int number, int index, long seconds) implements Line {}

        record Count(int number, int count) implements Line {}

        record Passed(int number, int index) implements Line {}

        record Failed(int number, int index, String name, String details) implements Line {}

        record Problem(String place, String details) implements Line {}

        record End(boolean failed) implements Line {}
    }

    /** Unlike a channel, it stays open if the thread is interrupted. */
    private final FileOutputStream file;

    ReportFile(Path path) throws IOException { file = new FileOutputStream(path.toFile(), true); }

    /** Reads a line without its end. */
    public static Line parse(String line) {
        List<String> fields = fieldsOf(line);
        return switch (fields.getFirst()) {
            case "stage" -> new Line.Stage(fields.get(1), Integer.parseInt(fields.get(2)), Integer.parseInt(fields.get(3)),
                    Long.parseLong(fields.get(4)));
            case "count" -> new Line.Count(Integer.parseInt(fields.get(1)), Integer.parseInt(fields.get(2)));
            case "passed" -> new Line.Passed(Integer.parseInt(fields.get(1)), Integer.parseInt(fields.get(2)));
            case "failed" -> new Line.Failed(Integer.parseInt(fields.get(1)), Integer.parseInt(fields.get(2)), fields.get(3),
                    fields.get(4));
            case "problem" -> new Line.Problem(fields.get(1), fields.get(2));
            case "end" -> new Line.End(Boolean.parseBoolean(fields.get(1)));
            default -> throw new IllegalArgumentException("unknown report: " + fields.getFirst());
        };
    }

    @Override
    public void stage(String description, int number, int index, long seconds) {
        write("stage", description, String.valueOf(number), String.valueOf(index), String.valueOf(seconds));
    }

    @Override
    public void count(TestList.Declared test, int count) { write("count", String.valueOf(test.number), String.valueOf(count)); }

    @Override
    public void passed(TestList.Declared test, int index, String name) {
        write("passed", String.valueOf(test.number), String.valueOf(index));
    }

    @Override
    public void failed(TestList.Declared test, int index, String name, String details) {
        write("failed", String.valueOf(test.number), String.valueOf(index), name, details);
    }

    @Override public void problem(String place, String details) { write("problem", place, details); }

    @Override public void end(boolean failed) { write("end", String.valueOf(failed)); }

    private synchronized void write(String... fields) {
        StringBuilder line = new StringBuilder();
        for (String field : fields) line.append(line.isEmpty() ? "" : "\t").append(escaped(field));
        try {
            file.write(line.append('\n').toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String escaped(String field) {
        return field.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n").replace("\r", "\\r");
    }

    private static List<String> fieldsOf(String line) {
        List<String> fields = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        for (int index = 0; index < line.length(); index++) {
            char character = line.charAt(index);
            if (character == '\t') {
                fields.add(field.toString());
                field.setLength(0);
            } else if (character == '\\') {
                char escaped = line.charAt(++index);
                field.append(switch (escaped) {
                    case 't' -> '\t';
                    case 'n' -> '\n';
                    case 'r' -> '\r';
                    default -> escaped;
                });
            } else field.append(character);
        }
        fields.add(field.toString());
        return fields;
    }
}
