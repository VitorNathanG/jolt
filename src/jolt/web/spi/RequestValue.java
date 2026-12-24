package jolt.web.spi;

import jolt.spi.Setting;

/** A value of a request that a route asks for. The setting has its name, type and default. */
public record RequestValue(Source source, Setting setting) {
    /** The part of a request that has the text. */
    public enum Source { PATH, QUERY }
}
