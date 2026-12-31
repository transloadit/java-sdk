package com.transloadit.sdk;

import com.sun.net.httpserver.HttpServer;
import com.transloadit.sdk.exceptions.LocalOperationException;
import com.transloadit.sdk.exceptions.RequestException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Checks how input streams are sent without resumable uploads.
 */
public class StreamUploadTest {
    private static final int SIZE = 3000000;

    // Bodies which have arrived completely.
    private final List<String> bodies = new CopyOnWriteArrayList<String>();
    // Counted down once the server has received a part of the content.
    private final CountDownLatch contentArrived = new CountDownLatch(1);
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private HttpServer server;
    private Transloadit transloadit;

    /**
     * Starts a server which records request bodies.
     *
     * @throws IOException if it can't be started.
     */
    @BeforeEach
    public void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        server.setExecutor(executor);
        server.createContext("/", exchange -> {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (int read = exchange.getRequestBody().read(buffer); read != -1;
                    read = exchange.getRequestBody().read(buffer)) {
                body.write(buffer, 0, read);
                if (body.size() > SIZE / 4) {
                    contentArrived.countDown();
                }
            }
            bodies.add(body.toString("ISO-8859-1"));
            byte[] answer = "{\"ok\":\"ASSEMBLY_COMPLETED\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, answer.length);
            exchange.getResponseBody().write(answer);
            exchange.close();
        });
        server.start();
        transloadit = new Transloadit("KEY", "SECRET", "http://127.0.0.1:" + server.getAddress().getPort());
    }

    /**
     * Stops the server.
     */
    @AfterEach
    public void tearDown() {
        server.stop(0);
        executor.shutdownNow();
    }

    /**
     * A stream like that of a network connection: it does not know what will arrive, and returns only small pieces.
     */
    private static class SlowStream extends ByteArrayInputStream {
        SlowStream(byte[] content) {
            super(content);
        }

        @Override
        public synchronized int available() {
            return 0;
        }

        @Override
        public synchronized int read(byte[] buffer, int offset, int length) {
            return super.read(buffer, offset, Math.min(length, 1000));
        }

        @Override
        public int read(byte[] buffer) {
            return read(buffer, 0, buffer.length);
        }
    }

    private static String content() {
        char[] content = new char[SIZE];
        for (int i = 0; i < SIZE; i++) {
            content[i] = (char) ('a' + i % 23);
        }
        return new String(content);
    }

    /**
     * Checks that a slow stream arrives completely, next to another one.
     *
     * @throws Exception if the request fails.
     */
    @Test
    public void sendsSlowStreamToItsEnd() throws Exception {
        String content = content();
        Assembly assembly = transloadit.newAssembly();
        assembly.addFile(new SlowStream(content.getBytes(StandardCharsets.UTF_8)), "slow");
        assembly.addFile(new ByteArrayInputStream("other content".getBytes(StandardCharsets.UTF_8)), "other");
        assembly.save(false);
        Assertions.assertEquals(1, bodies.size());
        Assertions.assertTrue(bodies.get(0).contains("\r\n\r\n" + content + "\r\n--"), "the slow stream is incomplete");
        Assertions.assertTrue(bodies.get(0).contains("\r\n\r\nother content\r\n--"));
    }

    /**
     * Checks that streams are sent as files. Without a file name, the API takes them for text fields.
     *
     * @throws Exception if the request fails.
     */
    @Test
    public void sendsStreamAsFile() throws Exception {
        Assembly assembly = transloadit.newAssembly();
        assembly.addFile(new ByteArrayInputStream(new byte[]{'a'}), "photo.jpg");
        assembly.save(false);
        Assertions.assertTrue(bodies.get(0).contains("name=\"photo.jpg\"; filename=\"photo.jpg\"\r\n"), bodies.get(0));
    }

    /**
     * Checks that a stream is sent while it is being read, and not first read into memory.
     *
     * @throws Exception if the request fails.
     */
    @Test
    public void doesNotKeepStreamInMemory() throws Exception {
        List<Boolean> hasArrived = new ArrayList<Boolean>();
        InputStream stream = new SlowStream(content().getBytes(StandardCharsets.UTF_8)) {
            @Override
            public synchronized int read(byte[] buffer, int offset, int length) {
                if (hasArrived.isEmpty() && pos > SIZE / 2) {
                    try {
                        hasArrived.add(contentArrived.await(10, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return super.read(buffer, offset, length);
            }
        };
        Assembly assembly = transloadit.newAssembly();
        assembly.addFile(stream, "slow");
        assembly.save(false);
        Assertions.assertEquals(Collections.singletonList(true), hasArrived);
    }

    /**
     * Checks that an error of the stream is reported, and that the server does not take the start for the whole file.
     */
    @Test
    public void reportsErrorOfStream() {
        IOException failure = new IOException("disk error");
        InputStream stream = new InputStream() {
            private int count = 0;

            @Override
            public int read() throws IOException {
                if (count++ > SIZE / 2) {
                    throw failure;
                }
                return 'a';
            }

            @Override
            public int read(byte[] buffer, int offset, int length) throws IOException {
                buffer[offset] = (byte) read();
                return 1;
            }
        };
        // Such an error is not retried either.
        transloadit.setQualifiedErrorsForRetry(new ArrayList<String>(Arrays.asList("java.io.IOException")));
        transloadit.setRetryAttemptsRequestException(1);
        Assembly assembly = transloadit.newAssembly();
        assembly.addFile(stream, "broken");
        LocalOperationException error = Assertions.assertThrows(LocalOperationException.class,
                () -> assembly.save(false));
        Assertions.assertSame(failure, error.getCause());
        Assertions.assertEquals(Collections.emptyList(), bodies);
    }

    /**
     * Checks that a request is still repeated if it failed before the stream was read.
     *
     * @throws Exception if the port can't be determined.
     */
    @Test
    public void repeatsRequestIfStreamIsUnread() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            closedPort = socket.getLocalPort();
        }
        Transloadit client = new Transloadit("KEY", "SECRET", "http://127.0.0.1:" + closedPort);
        client.setQualifiedErrorsForRetry(new ArrayList<String>(Arrays.asList("java.net.ConnectException")));
        client.setRetryAttemptsRequestException(1);
        InputStream stream = new ByteArrayInputStream(new byte[]{1, 2, 3});
        Request request = new Request(client);
        Assertions.assertThrows(RequestException.class, () -> request.post("/", new HashMap<String, Object>(), null,
                null, Collections.singletonMap("file", stream)));
        Assertions.assertEquals(0, request.retryAttemptsRequestExceptionLeft);
        Assertions.assertEquals(3, stream.available());
    }
}
