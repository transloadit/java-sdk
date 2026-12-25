package com.transloadit.sdk;

import io.tus.java.client.TusURLStore;
import io.tus.java.client.TusUpload;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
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
    private final List<TusUpload> openedUploads = new CopyOnWriteArrayList<TusUpload>();
    private boolean pauseDuringUpload;
    private boolean resumeAtOnce;
    private boolean resumeInPauseCallback;
    private boolean returnPlainUpload;

    /**
     * Starts the server and prepares an Assembly.
     * @throws IOException if the server cannot be started.
     */
    @BeforeEach
    public void setUp() throws IOException {
        new Random(1).nextBytes(content);
        server = new LocalTusServer();
        assembly = new Assembly(new Transloadit("KEY", "SECRET", server.getUrl())) {
            @Override
            protected TusUpload getTusUploadInstance(File file) throws FileNotFoundException {
                TusUpload upload = returnPlainUpload ? new TusUpload(file) : super.getTusUploadInstance(file);
                openedUploads.add(upload);
                return upload;
            }
        };
        assembly.setUploadChunkSize(1000);

        AssemblyListener listener = Mockito.mock(AssemblyListener.class);
        Mockito.doAnswer(invocation -> {
            error.compareAndSet(null, invocation.getArgument(0));
            return null;
        }).when(listener).onError(Mockito.any());
        Mockito.doAnswer(invocation -> {
            paused.set(true);
            if (resumeInPauseCallback) {
                assembly.resumeUploads();
            }
            return null;
        }).when(listener).onFileUploadPaused(Mockito.any());
        Mockito.doAnswer(invocation -> {
            progress.set(invocation.getArgument(0));
            if (pauseDuringUpload && progress.get() >= PAUSE_AFTER && pauseRequested.compareAndSet(false, true)) {
                assembly.pauseUploads();
                if (resumeAtOnce) {
                    assembly.resumeUploads();
                }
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
        setStoredAddress(null);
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
        // The upload thread cannot continue before the lock is released, so it finds itself paused again.
        synchronized (upload.lock) {
            assembly.resumeUploads();
            assembly.pauseUploads();
        }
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

        // The next attempt starts 500 ms after the failure and stays paused before it opens a new uploader.
        await(() -> assembly.threadList.get(0).mustReopen);
        Assertions.assertFalse(paused.get());
        assembly.resumeUploads();
        assertUploadCompletes();
    }

    /**
     * An upload, which is paused and resumed between two chunks, continues its running request.
     * @throws Exception if the test fails
     */
    @Test
    public void resumeAtOnceKeepsRequest() throws Exception {
        pauseDuringUpload = true;
        resumeAtOnce = true;
        assembly.addFile(createFile(), "field");
        assembly.save(true);

        assertUploadCompletes();
        Assertions.assertTrue(pauseRequested.get());
        Assertions.assertEquals(1, server.patchRequests.get());
    }

    /**
     * An upload can be resumed by the listener, which is told about the pause.
     * @throws Exception if the test fails
     */
    @Test
    public void resumeInPauseCallback() throws Exception {
        pauseDuringUpload = true;
        resumeInPauseCallback = true;
        assembly.addFile(createFile(), "field");
        assembly.save(true);

        assertUploadCompletes();
        Assertions.assertTrue(paused.get());
    }

    /**
     * Resuming a file or a stream is retried, if the server does not tell the offset at first.
     * @param isStream whether an input stream is uploaded
     * @throws Exception if the test fails
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void resumeIsRetried(boolean isStream) throws Exception {
        pauseDuringUpload = true;
        if (isStream) {
            assembly.addFile(new ByteArrayInputStream(content), "field");
        } else {
            assembly.addFile(createFile(), "field");
        }
        assembly.save(true);
        await(paused::get);

        server.offsetFailures.add(500);
        assembly.resumeUploads();
        assertUploadCompletes();
        Assertions.assertTrue(server.offsetFailures.isEmpty());
    }

    /**
     * The listener gets the error, if resuming fails for good. The file is closed.
     * @throws Exception if the test fails
     */
    @Test
    public void failedResumeIsReported() throws Exception {
        pauseDuringUpload = true;
        assembly.addFile(createFile(), "field");
        assembly.save(true);
        await(paused::get);

        server.offsetFailures.add(403);
        assembly.resumeUploads();
        await(assembly.threadList::isEmpty);
        Assertions.assertTrue(error.get().getMessage().contains("403"), error.get().toString());
        assertFilesClosed();
    }

    /**
     * An upload is not continued with the content of another file.
     * @param sameLength whether only the modification time tells the difference
     * @throws Exception if the test fails
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void changedFileIsNotContinued(boolean sameLength) throws Exception {
        pauseDuringUpload = true;
        File file = createFile();
        Assertions.assertTrue(file.setLastModified(1000000000000L));
        assembly.addFile(file, "field");
        assembly.save(true);
        await(paused::get);
        int sent = server.uploads.get(0).getBytes().length;

        Files.write(file.toPath(), new byte[sameLength ? SIZE : SIZE + 1]);
        Assertions.assertTrue(file.setLastModified(sameLength ? 1000000002000L : 1000000000000L));
        assembly.resumeUploads();
        await(() -> error.get() != null || assembly.threadList.isEmpty());
        Assertions.assertNotNull(error.get());
        Assertions.assertTrue(error.get().getMessage().contains("file was changed"), error.get().toString());
        Assertions.assertEquals(sent, server.uploads.get(0).getBytes().length);
        await(assembly.threadList::isEmpty);
        assertFilesClosed();
    }

    /**
     * The file is closed, if the first request of an upload fails.
     * @throws Exception if the test fails
     */
    @Test
    public void fileIsClosedIfOffsetIsUnknown() throws Exception {
        setStoredAddress(new URL(server.getUrl() + "/files/0"));
        server.offsetFailures.add(403);
        assembly.addFile(createFile(), "field");
        assembly.save(true);

        await(() -> error.get() != null);
        awaitFilesClosed();
    }

    /**
     * Aborting closes the files of running, paused and waiting uploads.
     * @throws Exception if the test fails
     */
    @Test
    public void abortClosesFiles() throws Exception {
        pauseDuringUpload = true;
        assembly.setMaxParallelUploads(1);
        assembly.addFile(createFile(), "a");
        assembly.addFile(createFile(), "b");
        assembly.save(true);
        await(paused::get);

        assembly.abortUploads();
        Assertions.assertEquals(2, openedUploads.size());
        awaitFilesClosed();
    }

    /**
     * Bytes which the server already had are counted as progress exactly once. A stream paused before anything was
     * sent stays at its position.
     * @param isStream whether an input stream is uploaded
     * @throws Exception if the test fails
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void storedBytesAreCounted(boolean isStream) throws Exception {
        LocalTusServer.Upload stored = new LocalTusServer.Upload("");
        stored.write(content, 2 * PAUSE_AFTER);
        setStoredAddress(new URL(server.getUrl() + "/files/" + server.add(stored)));
        // The first progress is the offset of the server, so the upload is paused before it sends anything.
        pauseDuringUpload = true;
        if (isStream) {
            assembly.addFile(new ByteArrayInputStream(content), "field");
        } else {
            assembly.addFile(createFile(), "field");
        }
        assembly.save(true);

        await(paused::get);
        Assertions.assertEquals(2 * PAUSE_AFTER, progress.get());
        Assertions.assertEquals(0, server.patchRequests.get());
        assembly.resumeUploads();
        assertUploadCompletes();
        Assertions.assertEquals(SIZE, progress.get());
    }

    /**
     * The error of a file, whose upload cannot open it again, does not advise to add a file.
     * @throws Exception if the test fails
     */
    @Test
    public void plainUploadOfFileFailsWithoutAdvice() throws Exception {
        returnPlainUpload = true;
        server.dropConnectionOnceAfter(DROP_AFTER);
        assembly.addFile(createFile(), "field");
        assembly.save(true);

        await(() -> error.get() != null);
        Assertions.assertTrue(error.get().getMessage().contains("not retried"), error.get().toString());
        Assertions.assertFalse(error.get().getMessage().contains("java.io.File"), error.get().toString());
    }

    /**
     * Uploads which are created at the same time get their own addresses.
     * @throws Exception if the test fails
     */
    @Test
    public void parallelUploads() throws Exception {
        int count = 30;
        assembly.setMaxParallelUploads(count);
        for (int i = 0; i < count; i++) {
            assembly.addFile(new ByteArrayInputStream(content), "field" + i);
        }
        assembly.save(true);

        await(() -> error.get() != null || assembly.threadList.isEmpty());
        Assertions.assertNull(error.get());
        Assertions.assertEquals(count, server.uploads.size());
        for (LocalTusServer.Upload upload : server.uploads) {
            Assertions.assertArrayEquals(content, upload.getBytes());
        }
    }

    private void setStoredAddress(URL address) {
        assembly.setTusURLStore(new TusURLStore() {
            @Override
            public void set(String fingerprint, URL url) {
            }

            @Override
            public URL get(String fingerprint) {
                return address;
            }

            @Override
            public void remove(String fingerprint) {
            }
        });
    }

    private void assertFilesClosed() {
        for (TusUpload upload : openedUploads) {
            Assertions.assertTrue(isClosed(upload));
        }
    }

    private void awaitFilesClosed() throws InterruptedException {
        await(() -> openedUploads.stream().allMatch(UploadRetryTest::isClosed));
    }

    private static boolean isClosed(TusUpload upload) {
        try {
            upload.getInputStream().available();
            return false;
        } catch (IOException e) {
            return true;
        }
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
