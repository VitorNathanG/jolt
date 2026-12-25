package jolt.source;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Map;

/**
 * What tells a changed file from an unchanged one without reading it. The change time, which programs cannot set, reveals a write that
 * restores the size and modification time. The number of the file reveals another one in its place.
 */
record FileStamp(long size, FileTime modified, FileTime changed, long number) {
    static FileStamp of(Path path) throws IOException {
        Map<String, Object> attributes = Files.readAttributes(path, "unix:size,lastModifiedTime,ctime,ino");
        return new FileStamp((Long) attributes.get("size"), (FileTime) attributes.get("lastModifiedTime"), (FileTime) attributes.get("ctime"),
                (Long) attributes.get("ino"));
    }
}
