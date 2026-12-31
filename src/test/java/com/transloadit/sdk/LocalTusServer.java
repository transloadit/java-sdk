package com.transloadit.sdk;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Local server, which creates Assemblies and really stores the tus uploads it receives.
 * It can drop the connection once in the middle of an upload.
 */
class LocalTusServer implements AutoCloseable {
    /**
     * An upload as seen by the server.
     */
    static class Upload {
        final String metadata;
        final ByteArrayOutputStream data = new ByteArrayOutputStream();

        Upload(String metadata) {
            this.metadata = metadata;
        }

        /**
         * Returns a decoded value of the Upload-Metadata header.
         * @param key name of the value
         * @return the value or null
         */
        String getMetadata(String key) {
            for (String pair : metadata.split(",")) {
                String[] parts = pair.split(" ");
                if (parts[0].equals(key)) {
                    return new String(Base64.getDecoder().decode(parts[1]), StandardCharsets.UTF_8);
                }
            }
            return null;
        }

        synchronized byte[] getBytes() {
            return data.toByteArray();
        }

        synchronized void write(byte[] buffer, int length) {
            data.write(buffer, 0, length);
        }
    }

    final List<Upload> uploads = new CopyOnWriteArrayList<Upload>();
    // Status codes for the next requests asking for an offset.
    final Queue<Integer> offsetFailures = new ConcurrentLinkedQueue<Integer>();
    final AtomicInteger patchRequests = new AtomicInteger();
    final AtomicInteger droppedConnections = new AtomicInteger();
    private final AtomicInteger dropAfterBytes = new AtomicInteger(-1);
    // Offset told to the client by the next requests asking for it, instead of the real one.
    final Queue<String> wrongOffsets = new ConcurrentLinkedQueue<String>();
    // Method and Transloadit-Client header of each upload request and each request for the update stream.
    final List<String> clientHeaders = new CopyOnWriteArrayList<String>();
    // If set, the update stream stays open and sends the final event only once this is counted down.
    volatile CountDownLatch finishUpdates;
    // If set, requests for the update stream fail.
    volatile boolean refuseUpdates;
    // The redirect_url of the Template. Like the API, the server then redirects unless the query prevents it.
    volatile String redirectUrl;
    // Called before the server answers a request asking for an offset.
    volatile Runnable beforeOffset = () -> { };
    final AtomicInteger openUpdateStreams = new AtomicInteger();
    private final HttpServer server;
    private RefusingProxy proxy;
    private final ExecutorService executor = Executors.newCachedThreadPool();

    LocalTusServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("localhost"), 0), 0);
        server.createContext("/assemblies", this::handleAssembly);
        server.createContext("/files", this::handleTus);
        server.createContext("/updates", this::handleUpdates);
        server.setExecutor(executor);
        server.start();
    }

    String getUrl() {
        return "http://localhost:" + (proxy == null ? server.getAddress().getPort() : proxy.getPort());
    }

    /**
     * Closes the connections of the first upload requests before their body is read. This changes the address of
     * the server.
     * @param count number of refused requests
     * @return the proxy which refuses them
     */
    RefusingProxy refuseUploadRequests(int count) throws IOException {
        proxy = new RefusingProxy(server.getAddress().getPort(), count);
        return proxy;
    }

    /**
     * Drops the connection of the next upload request after the server has stored the given number of bytes.
     * @param bytes number of bytes
     */
    void dropConnectionOnceAfter(int bytes) {
        dropAfterBytes.set(bytes);
    }

    /**
     * Adds an upload.
     * @param upload the upload
     * @return its index, which is part of its address
     */
    synchronized int add(Upload upload) {
        uploads.add(upload);
        return uploads.size() - 1;
    }

    private void handleAssembly(HttpExchange exchange) throws IOException {
        drain(exchange.getRequestBody());
        String url = getUrl() + exchange.getRequestURI().getPath();
        byte[] body = ("{\"ok\":\"ASSEMBLY_UPLOADING\",\"assembly_url\":\"" + url + "\",\"assembly_ssl_url\":\"" + url
                + "\",\"tus_url\":\"" + getUrl() + "/files\",\"update_stream_url\":\"" + getUrl()
                + "/updates\"}").getBytes(StandardCharsets.UTF_8);
        boolean isRedirect = redirectUrl != null && !"redirect=false".equals(exchange.getRequestURI().getQuery());
        if (isRedirect) {
            exchange.getResponseHeaders().set("Location", redirectUrl);
        }
        exchange.sendResponseHeaders(isRedirect ? 302 : 200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private void handleUpdates(HttpExchange exchange) throws IOException {
        recordClientHeader("updates", exchange);
        if (refuseUpdates) {
            respond(exchange, 503);
            return;
        }
        byte[] body = "data: assembly_finished\n\n".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        openUpdateStreams.incrementAndGet();
        try {
            // Writing fails as soon as the client has closed the connection.
            while (finishUpdates != null && !finishUpdates.await(20, TimeUnit.MILLISECONDS)) {
                exchange.getResponseBody().write(":\n".getBytes(StandardCharsets.UTF_8));
                exchange.getResponseBody().flush();
            }
            exchange.getResponseBody().write(body);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            openUpdateStreams.decrementAndGet();
            exchange.close();
        }
    }

    private void recordClientHeader(String request, HttpExchange exchange) {
        clientHeaders.add(request + " " + String.join(",", exchange.getRequestHeaders()
                .getOrDefault("Transloadit-Client", Collections.<String>emptyList())));
    }

    private void handleTus(HttpExchange exchange) throws IOException {
        String override = exchange.getRequestHeaders().getFirst("X-HTTP-Method-Override");
        recordClientHeader(override == null ? exchange.getRequestMethod() : override, exchange);
        String path = exchange.getRequestURI().getPath();
        if (path.equals("/files")) {
            int index = add(new Upload(exchange.getRequestHeaders().getFirst("Upload-Metadata")));
            exchange.getResponseHeaders().set("Location", getUrl() + "/files/" + index);
            respond(exchange, 201);
            return;
        }

        if (exchange.getRequestMethod().equals("HEAD")) {
            beforeOffset.run();
        }
        Integer failure = exchange.getRequestMethod().equals("HEAD") ? offsetFailures.poll() : null;
        if (failure != null) {
            respond(exchange, failure);
            return;
        }
        Upload upload = uploads.get(Integer.parseInt(path.substring("/files/".length())));
        if (!exchange.getRequestMethod().equals("HEAD")) {
            patchRequests.incrementAndGet();
            if (Integer.parseInt(exchange.getRequestHeaders().getFirst("Upload-Offset")) != upload.getBytes().length) {
                drain(exchange.getRequestBody());
                respond(exchange, 409);
                return;
            }
            receive(exchange.getRequestBody(), upload);
        }
        String wrongOffset = exchange.getRequestMethod().equals("HEAD") ? wrongOffsets.poll() : null;
        exchange.getResponseHeaders().set("Upload-Offset",
                wrongOffset == null ? Integer.toString(upload.getBytes().length) : wrongOffset);
        respond(exchange, exchange.getRequestMethod().equals("HEAD") ? 200 : 204);
    }

    private void receive(InputStream body, Upload upload) throws IOException {
        int remaining = dropAfterBytes.getAndSet(-1);
        byte[] buffer = new byte[1000];
        int read;
        while (remaining != 0) {
            read = body.read(buffer, 0, remaining > 0 ? Math.min(remaining, buffer.length) : buffer.length);
            if (read == -1) {
                return;
            }
            upload.write(buffer, read);
            if (remaining > 0) {
                remaining -= read;
            }
        }
        droppedConnections.incrementAndGet();
        // The HTTP server closes the connection without a response, if the handler fails.
        throw new IOException("drop connection");
    }

    private static void drain(InputStream body) throws IOException {
        byte[] buffer = new byte[1000];
        while (body.read(buffer) != -1) {
            continue;
        }
    }

    private static void respond(HttpExchange exchange, int status) throws IOException {
        // On Java 8, this server sometimes drops a connection while the client uses it again.
        exchange.getResponseHeaders().set("Connection", "close");
        exchange.getResponseHeaders().set("Tus-Resumable", "1.0.0");
        exchange.sendResponseHeaders(status, -1);
        exchange.close();
    }

    @Override
    public void close() {
        if (proxy != null) {
            proxy.close();
        }
        server.stop(0);
        executor.shutdownNow();
    }
}
