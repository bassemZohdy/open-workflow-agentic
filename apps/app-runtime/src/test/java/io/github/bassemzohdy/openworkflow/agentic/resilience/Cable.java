package io.github.bassemzohdy.openworkflow.agentic.resilience;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** The connection to the database, which a test can cut. */
final class Cable implements AutoCloseable {

    private final URI database;
    private final ServerSocket entry;
    private final Set<Socket> open = ConcurrentHashMap.newKeySet();
    private final Set<Socket> silent = ConcurrentHashMap.newKeySet();
    private volatile boolean cut;
    private volatile boolean blocked;

    /** @param url for JDBC */
    Cable(String url) throws IOException {
        database = URI.create(url.substring("jdbc:".length()));
        entry = new ServerSocket(0, 200, InetAddress.getLoopbackAddress());
        Thread.ofVirtual().start(this::accept);
    }

    /** The address of the database behind this cable, for JDBC. */
    String url() {
        return "jdbc:postgresql://localhost:" + entry.getLocalPort() + database.getPath();
    }

    /** All connections break, and nobody gets a new one. */
    void cut() {
        cut = true;
        open.forEach(Cable::close);
    }

    /** Nothing gets through any more, but nobody gets to know it. */
    void block() {
        blocked = true;
        silent.addAll(open);
    }

    /** Connections that were blocked stay so, as after a failure of the network: not even their end gets through. */
    void repair() {
        cut = false;
        blocked = false;
    }

    private void accept() {
        while (!entry.isClosed()) {
            try {
                Socket client = entry.accept();
                open.add(client);
                if (cut) {
                    close(client);
                    continue;
                }
                Socket server = new Socket(database.getHost(), database.getPort() < 0 ? 5432 : database.getPort());
                open.add(server);
                client.setTcpNoDelay(true); // Otherwise each question to the database can take 40 ms longer.
                server.setTcpNoDelay(true);
                Thread.ofVirtual().start(() -> copy(client, server));
                Thread.ofVirtual().start(() -> copy(server, client));
            } catch (IOException closed) {
                // The test cuts the connection, or ends.
            }
        }
    }

    private void copy(Socket from, Socket to) {
        try (from; to; InputStream in = from.getInputStream(); OutputStream out = to.getOutputStream()) {
            byte[] some = new byte[8192];
            while (true) {
                int length = in.read(some);
                if (blocked || silent.contains(from)) {
                    silent.addAll(List.of(from, to));
                    Thread.sleep(Long.MAX_VALUE);
                }
                if (length < 0) {
                    return;
                }
                out.write(some, 0, length);
            }
        } catch (IOException | InterruptedException broken) {
            // The other side gets to know it.
        } finally {
            open.remove(from);
            open.remove(to);
        }
    }

    private static void close(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // It is closed.
        }
    }

    @Override
    public void close() throws IOException {
        entry.close();
        cut();
    }
}
