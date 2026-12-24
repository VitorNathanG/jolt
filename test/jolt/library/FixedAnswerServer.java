package jolt.library;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Gives the same answer to every HTTP request. The answer can be incomplete. */
public final class FixedAnswerServer implements AutoCloseable {
    private final ServerSocket server = new ServerSocket(0, 0, InetAddress.getLoopbackAddress());
    private final List<Socket> open = new CopyOnWriteArrayList<>();
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final String head;
    private final byte[] body;
    private final boolean staysOpen;

    /** The head has the status and the fields, separated by line feeds. A connection can stay open after the answer. */
    public FixedAnswerServer(String head, byte[] body, boolean staysOpen) throws IOException {
        this.head = head;
        this.body = body;
        this.staysOpen = staysOpen;
        Thread.ofVirtual().start(this::serve);
    }

    private void serve() {
        try {
            while (true) {
                Socket connection = server.accept();
                open.add(connection);
                var request = new BufferedReader(new InputStreamReader(connection.getInputStream(), StandardCharsets.US_ASCII));
                requests.add(request.readLine());
                while (!request.readLine().isEmpty()) { }
                connection.getOutputStream().write(("HTTP/1.1 " + head + "\n\n").replace("\n", "\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                connection.getOutputStream().write(body);
                if (!staysOpen) connection.close();
            }
        } catch (IOException e) {
            // The test has closed the server, or it fails because an answer is missing.
        }
    }

    public int port() { return server.getLocalPort(); }

    /** The first line of each request. */
    public List<String> requests() { return List.copyOf(requests); }

    @Override
    public void close() throws IOException {
        server.close();
        for (Socket connection : open) connection.close();
    }
}
