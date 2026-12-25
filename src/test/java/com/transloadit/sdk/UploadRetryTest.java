package com.transloadit.sdk;

import io.tus.java.client.TusURLStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * Checks against a local server how uploads behave if the connection breaks.
 */
public class UploadRetryTest {
    private static final int SIZE = 200000;
    private static final int DROP_AFTER = 20000;
    // The same number of bytes, so that the client pauses before it can notice the dropped connection.
    private static final int PAUSE_AFTER = DROP_AFTER;

    @TempDir
    Path directory;

    private final byte[] content = new byte[SIZE];
    private final AtomicReference<Exception> error = new AtomicReference<Exception>();
    private final AtomicLong progress = new AtomicLong();
    private final AtomicBoolean pauseRequested = new AtomicBoolean();
    private final AtomicBoolean paused = new AtomicBoolean();
    private LocalTusServer server;
    private Assembly assembly;
    private boolean pauseDuringUpload;

    /**
     * Starts the server and prepares an Assembly.
     * @throws IOException if the server cannot be started.
     */
    @BeforeEach
    public void setUp() throws IOException {
        new Random(1).nextBytes(content);
        server = new LocalTusServer();
        assembly = new Assembly(new Transloadit("KEY", "SECRET", server.getUrl()));
        assembly.setUploadChunkSize(1000);

        AssemblyListener listener = Mockito.mock(AssemblyListener.class);
        Mockito.doAnswer(invocation -> {
            error.compareAndSet(null, invocation.getArgument(0));
            return null;
        }).when(listener).onError(Mockito.any());
        Mockito.doAnswer(invocation -> {
            paused.set(true);
            return null;
        }).when(listener).onFileUploadPaused(Mockito.any());
        Mockito.doAnswer(invocation -> {
            progress.set(invocation.getArgument(0));
            if (pauseDuringUpload && progress.get() >= PAUSE_AFTER && pauseRequested.compareAndSet(false, true)) {
                assembly.pauseUploads();
            }
            return null;
        }).when(listener).onFileUploadProgress(Mockito.anyLong(), Mockito.anyLong());
        // Set directly, as the setter would also make the Assembly wait for server sent events.
        assembly.assemblyListener = listener;
    }

    /**
     * Stops the server.
     */
    @AfterEach
    public void tearDown() {
        assembly.abortUploads();
        server.close();
    }

    /**
     * A file upload continues at the offset of the server after the connection was dropped.
     * @throws Exception if the test fails
     */
    @Test
    public void fileUploadContinuesAfterDroppedConnection() throws Exception {
        server.dropConnectionOnceAfter(DROP_AFTER);
        assembly.addFile(createFile(), "field");
        assembly.save(true);

        assertUploadCompletes();
        Assertions.assertEquals(1, server.droppedConnections.get());
        Assertions.assertEquals(2, server.patchRequests.get());
        Assertions.assertEquals(SIZE, progress.get());
    }

    /**
     * A retry continues its own upload, even if the store does not know the address (any more).
     * @throws Exception if the test fails
     */
    @Test
    public void retryKeepsUploadAddress() throws Exception {
        assembly.setTusURLStore(new TusURLStore() {
            @Override
            public void set(String fingerprint, URL url) {
            }

            @Override
            public URL get(String fingerprint) {
                return null;
            }

            @Override
            public void remove(String fingerprint) {
            }
        });
        server.dropConnectionOnceAfter(DROP_AFTER);
        assembly.addFile(createFile(), "field");
        assembly.save(true);

        assertUploadCompletes();
    }

    /**
     * An input stream cannot be read again, so the upload fails at once and says why.
     * @throws Exception if the test fails
     */
    @Test
    public void streamUploadFailsClearlyAfterDroppedConnection() throws Exception {
        server.dropConnectionOnceAfter(DROP_AFTER);
        assembly.addFile(new ByteArrayInputStream(content), "field");
        assembly.save(true);

        await(() -> error.get() != null);
        Assertions.assertTrue(error.get().getMessage().contains("input stream cannot be read again"),
                error.get().toString());
        Assertions.assertNotNull(error.get().getCause());
        Assertions.assertEquals(1, server.patchRequests.get());
    }

    /**
     * Pausing and resuming works without a broken connection.
     * @throws Exception if the test fails
     */
    @Test
    public void pauseAndResume() throws Exception {
        pauseDuringUpload = true;
        assembly.addFile(createFile(), "field");
        assembly.save(true);

        await(paused::get);
        Assertions.assertTrue(server.uploads.get(0).getBytes().length < SIZE);
        assembly.resumeUploads();
        assertUploadCompletes();
    }

    /**
     * Pausing and resuming works for input streams, as they are not closed by a pause.
     * @throws Exception if the test fails
     */
    @Test
    public void pauseAndResumeStream() throws Exception {
        pauseDuringUpload = true;
        assembly.addFile(new ByteArrayInputStream(content), "field");
        assembly.save(true);

        await(paused::get);
        assembly.resumeUploads();
        assertUploadCompletes();
    }

    /**
     * An input stream continues at the right position, if it is paused again before anything has been sent.
     * @throws Exception if the test fails
     */
    @Test
    public void pauseStreamTwiceWithoutSending() throws Exception {
        pauseDuringUpload = true;
        assembly.addFile(new ByteArrayInputStream(content), "field");
        assembly.save(true);
        await(paused::get);

        TusUploadRunnable upload = assembly.threadList.get(0);
        paused.set(false);
        // The upload thread cannot continue before the lock is released, so it finds itself paused again.
        synchronized (upload.lock) {
            assembly.resumeUploads();
            assembly.pauseUploads();
        }
        await(paused::get);
        assembly.resumeUploads();
        assertUploadCompletes();
    }

    /**
     * An upload, which was paused while its connection was broken, stays paused and can be resumed.
     * @throws Exception if the test fails
     */
    @Test
    public void resumeAfterRetryWhilePaused() throws Exception {
        server.dropConnectionOnceAfter(DROP_AFTER);
        pauseDuringUpload = true;
        assembly.addFile(createFile(), "field");
        assembly.save(true);

        await(paused::get);
        Assertions.assertEquals(DROP_AFTER, server.uploads.get(0).getBytes().length);
        assembly.resumeUploads();
        assertUploadCompletes();
    }

    /**
     * An upload can be resumed while it waits for its next attempt.
     * @throws Exception if the test fails
     */
    @Test
    public void resumeWhileWaitingForRetry() throws Exception {
        server.dropConnectionOnceAfter(DROP_AFTER);
        pauseDuringUpload = true;
        assembly.addFile(createFile(), "field");
        assembly.save(true);

        await(() -> pauseRequested.get() && server.droppedConnections.get() == 1);
        Thread.sleep(150); // The next attempt starts after 500 ms.
        Assertions.assertFalse(paused.get());
        assembly.resumeUploads();
        assertUploadCompletes();
    }

    private File createFile() throws IOException {
        return Files.write(directory.resolve("upload.bin"), content).toFile();
    }

    private void assertUploadCompletes() throws InterruptedException {
        await(() -> error.get() != null || assembly.threadList.isEmpty());
        Assertions.assertNull(error.get());
        Assertions.assertEquals(1, server.uploads.size());
        Assertions.assertArrayEquals(content, server.uploads.get(0).getBytes());
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long end = System.currentTimeMillis() + 10000;
        while (!condition.getAsBoolean()) {
            Assertions.assertTrue(System.currentTimeMillis() < end, "timed out");
            Thread.sleep(10);
        }
    }
}
