package jolt.config;

import java.time.Duration;
import java.util.stream.Stream;
import jolt.spi.Setting.Basic;

/** The limits for running requests and for closing objects as the sources have them. */
public record EndSettings(SettingText requests, SettingText closing) {
    private static final Duration LONGEST = Duration.ofHours(1);

    public static EndSettings in(SettingSources sources, Duration defaultRequests, Duration defaultClosing) {
        return new EndSettings(sources.findOrDefault(SettingSources.END_REQUESTS, defaultRequests.toString()),
                sources.findOrDefault(SettingSources.END_CLOSING, defaultClosing.toString()));
    }

    /** Fails with a {@link ConfigurationException} if the text cannot be used. */
    public Duration requestLimit() { return limit(SettingSources.END_REQUESTS, requests); }

    /** Fails with a {@link ConfigurationException} if the text cannot be used. */
    public Duration closingLimit() { return limit(SettingSources.END_CLOSING, closing); }

    /** The keys whose texts differ both from those at the start and from the previous ones. */
    public Stream<String> changesSince(EndSettings start, EndSettings previous) {
        return Stream.concat(
                requests.changedSince(start.requests, previous.requests) ? Stream.of(SettingSources.END_REQUESTS) : Stream.empty(),
                closing.changedSince(start.closing, previous.closing) ? Stream.of(SettingSources.END_CLOSING) : Stream.empty());
    }

    private static Duration limit(String key, SettingText text) {
        text.requireDecoded(key);
        return SettingConverter.convert(Basic.DURATION, text.value()).map(Duration.class::cast)
                .filter(limit -> limit.isPositive() && limit.compareTo(LONGEST) <= 0)
                .orElseThrow(() -> new ConfigurationException(key + " in " + text.source()
                        + " is not a duration longer than zero and at most " + LONGEST + ", such as PT5S"));
    }
}
