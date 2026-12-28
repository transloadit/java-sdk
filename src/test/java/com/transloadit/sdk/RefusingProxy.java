package com.transloadit.sdk;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Forwards connections to a server, but closes those with the first upload requests before reading their body.
 * The HTTP server of the JDK cannot do that, because it always asks for the body before it calls a handler.
 * It only looks at the first request of a connection, so the server must not keep connections open.
 */
class RefusingProxy implements AutoCloseable {
    final AtomicInteger refused = new AtomicInteger();
    // How many of the next upload requests are refused.
    final AtomicInteger remaining;
    private final int port;
    private final ServerSocket socket = new ServerSocket(0, 50, InetAddress.getByName("localhost"));
    private final ExecutorService executor = Executors.newCachedThreadPool();

    /**
     * Starts the proxy.
     * @param port port of the server
     * @param count how many upload requests are refused
     */
    RefusingProxy(int port, int count) throws IOException {
        this.port = port;
        remaining = new AtomicInteger(count);
        executor.execute(() -> {
            try {
                while (true) {
                    Socket client = socket.accept();
                    executor.execute(() -> handle(client));
                }
            } catch (IOException e) {
                // The proxy was closed.
            }
        });
    }

    int getPort() {
        return socket.getLocalPort();
    }

    private void handle(Socket client) {
        try (Socket opened = client) {
            byte[] head = readHead(client.getInputStream());
            if (new String(head, StandardCharsets.ISO_8859_1).contains("Upload-Offset")
                    && remaining.getAndDecrement() > 0) {
                refused.incrementAndGet();
                return;
            }
            try (Socket server = new Socket(InetAddress.getByName("localhost"), port)) {
                server.getOutputStream().write(head);
                executor.execute(() -> copy(client, server));
                copy(server, client);
            }
        } catch (IOException e) {
            // The client notices the closed connection.
        }
    }

    private static byte[] readHead(InputStream input) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int next;
        while (!head.toString("ISO-8859-1").endsWith("\r\n\r\n") && (next = input.read()) != -1) {
            head.write(next);
        }
        return head.toByteArray();
    }

    private static void copy(Socket from, Socket to) {
        byte[] buffer = new byte[1000];
        int read;
        try {
            InputStream input = from.getInputStream();
            OutputStream output = to.getOutputStream();
            while ((read = input.read(buffer)) != -1) {
                output.write(buffer, 0, read);
            }
        } catch (IOException e) {
            // The other direction is finished.
        }
    }

    @Override
    public void close() {
        try {
            socket.close();
        } catch (IOException e) {
            // Nothing is left to do.
        }
        executor.shutdownNow();
    }
}
