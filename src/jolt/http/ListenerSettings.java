package jolt.http;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.Optional;
import java.util.stream.Stream;
import jolt.config.ConfigurationException;
import jolt.config.SettingSources;
import jolt.config.SettingText;

/** The address and port of the HTTP server as the sources have them. They are converted only when the server starts. */
public record ListenerSettings(SettingText address, SettingText port) {
    private static final int HIGHEST_PORT = 65_535;

    public static ListenerSettings in(SettingSources sources) {
        return new ListenerSettings(sources.findOrDefault(SettingSources.HTTP_ADDRESS, "127.0.0.1"),
                sources.findOrDefault(SettingSources.HTTP_PORT, "8080"));
    }

    /** The keys whose texts differ both from those at the start and from the previous ones. */
    public Stream<String> changesSince(ListenerSettings start, ListenerSettings previous) {
        return Stream.concat(
                changed(address, start.address, previous.address) ? Stream.of(SettingSources.HTTP_ADDRESS) : Stream.empty(),
                changed(port, start.port, previous.port) ? Stream.of(SettingSources.HTTP_PORT) : Stream.empty());
    }

    private static boolean changed(SettingText text, SettingText start, SettingText previous) {
        return !text.value().equals(start.value()) && !text.value().equals(previous.value());
    }

    /** Fails with a {@link ConfigurationException} for the first setting that cannot be used, first of all the port. */
    InetSocketAddress toSocketAddress() {
        port.requireDecoded(SettingSources.HTTP_PORT);
        int number = portNumber().orElseThrow(() -> new ConfigurationException(
                SettingSources.HTTP_PORT + " in " + port.source() + " is not a port from 0 to " + HIGHEST_PORT));
        address.requireDecoded(SettingSources.HTTP_ADDRESS);
        return new InetSocketAddress(resolve(), number);
    }

    private Optional<Integer> portNumber() {
        try {
            return Optional.of(Integer.parseInt(port.value().strip())).filter(number -> number >= 0 && number <= HIGHEST_PORT);
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    /** The JDK would take an empty name for the loopback address. */
    private InetAddress resolve() {
        String name = address.value().strip();
        try {
            if (!name.isEmpty()) return InetAddress.getByName(name);
        } catch (UnknownHostException e) {
            // The message below replaces that of the exception.
        }
        throw new ConfigurationException(SettingSources.HTTP_ADDRESS + " in " + address.source() + " cannot be resolved");
    }

    /** What the server was told to listen on, and which sources did so. */
    String description() {
        String name = address.value().strip();
        return (name.contains(":") && !name.startsWith("[") ? "[" + name + "]" : name) + ":" + port.value().strip()
                + " (address from " + address.source() + ", port from " + port.source() + ")";
    }
}
