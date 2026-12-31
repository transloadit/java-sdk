package com.transloadit.sdk;

import javax.net.ServerSocketFactory;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Local test server that records every request line exactly as it was received.
 */
class RequestLineServer implements AutoCloseable {
    final List<String> requestLines = new CopyOnWriteArrayList<String>();
    final AtomicInteger connections = new AtomicInteger();
    private final ServerSocket socket;
    private final String scheme;
    private volatile String response;

    RequestLineServer() throws IOException {
        this("http", ServerSocketFactory.getDefault());
    }

    RequestLineServer(String scheme, ServerSocketFactory socketFactory) throws IOException {
        this.scheme = scheme;
        this.socket = socketFactory.createServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        respondWith("200 OK", "", "{\"ok\":\"ASSEMBLY_COMPLETED\"}");
        Thread thread = new Thread(this::serve);
        thread.setDaemon(true);
        thread.start();
    }

    int getPort() {
        return socket.getLocalPort();
    }

    String getUrl() {
        return scheme + "://127.0.0.1:" + getPort();
    }

    void respondWith(String status, String header, String body) {
        response = "HTTP/1.1 " + status + "\r\n" + header + "Connection: close\r\nContent-Length: "
                + body.getBytes(StandardCharsets.UTF_8).length + "\r\n\r\n" + body;
    }

    private void serve() {
        while (!socket.isClosed()) {
            try (Socket client = socket.accept()) {
                connections.incrementAndGet();
                InputStream in = client.getInputStream();
                String requestLine = readLine(in);
                if (requestLine.isEmpty()) {
                    continue;
                }
                requestLines.add(requestLine);
                int length = 0;
                for (String line = readLine(in); !line.isEmpty(); line = readLine(in)) {
                    if (line.toLowerCase(Locale.ROOT).startsWith("content-length:")) {
                        length = Integer.parseInt(line.substring(line.indexOf(':') + 1).trim());
                    }
                }
                while (length > 0 && in.read() != -1) {
                    length--;
                }
                client.getOutputStream().write(response.getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                // the client or the server has been closed
            }
        }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        for (int b = in.read(); b != -1 && b != '\n'; b = in.read()) {
            if (b != '\r') {
                line.write(b);
            }
        }
        return new String(line.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }
}
