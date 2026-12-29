package com.transloadit.sdk;

import com.transloadit.sdk.exceptions.LocalOperationException;
import com.transloadit.sdk.exceptions.RequestException;
import io.tus.java.client.ProtocolException;
import io.tus.java.client.TusURLStore;
import io.tus.java.client.TusUpload;
import io.tus.java.client.TusUploader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.mockito.stubbing.Answer;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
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
    private final List<Exception> errors = new CopyOnWriteArrayList<Exception>();
    private final AtomicReference<Exception> error = new AtomicReference<Exception>();
    private final AtomicLong progress = new AtomicLong();
    private final AtomicBoolean pauseRequested = new AtomicBoolean();
    private final AtomicBoolean paused = new AtomicBoolean();
    private LocalTusServer server;
    private Assembly assembly;
    private AssemblyListener listener;
    private final List<TusUpload> openedUploads = new CopyOnWriteArrayList<TusUpload>();
    private boolean pauseDuringUpload;
    private boolean resumeAtOnce;
    private boolean resumeInPauseCallback;
    private boolean returnPlainUpload;
    private boolean invertContent;
    private int declaredSize;
    private boolean abortWhileOpening;
    private boolean abortDuringUpload;
    private Runnable beforeAbort = () -> { };
    private Runnable afterAbort = () -> { };
    private CyclicBarrier failures;
    private int pauseAfter = PAUSE_AFTER;
    private final AtomicReference<Thread> uploadThread = new AtomicReference<Thread>();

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
                if (invertContent) {
                    upload.setInputStream(new InvertedInputStream(upload.getInputStream()));
                }
                if (declaredSize > 0) {
                    upload.setSize(declaredSize);
                }
                openedUploads.add(upload);
                if (abortWhileOpening) {
                    beforeAbort.run();
                    assembly.abortUploads();
                    afterAbort.run();
                }
                return upload;
            }

            @Override
            protected synchronized void updateUploadProgress(long uploadedBytes) {
                super.updateUploadProgress(uploadedBytes);
                if (abortDuringUpload) {
                    beforeAbort.run();
                    abortUploads();
                }
            }

            @Override
            protected void threadThrowsRequestException(String s, Exception e) {
                if (failures != null) {
                    try {
                        failures.await(10, TimeUnit.SECONDS);
                    } catch (Exception failure) {
                        errors.add(failure);
                    }
                }
                super.threadThrowsRequestException(s, e);
            }
        };
        assembly.setUploadChunkSize(1000);

        listener = Mockito.mock(AssemblyListener.class);
        Mockito.doAnswer(invocation -> {
            errors.add(invocation.getArgument(0));
            error.compareAndSet(null, invocation.getArgument(0));
            return null;
        }).when(listener).onError(Mockito.any());
        Mockito.doAnswer(invocation -> {
            uploadThread.set(Thread.currentThread());
            paused.set(true);
            if (resumeInPauseCallback) {
                assembly.resumeUploads();
            }
            return null;
        }).when(listener).onFileUploadPaused(Mockito.any());
        Mockito.doAnswer(invocation -> {
            progress.set(invocation.getArgument(0));
            if (pauseDuringUpload && progress.get() >= pauseAfter && pauseRequested.compareAndSet(false, true)) {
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
     * A stream upload is retried if its request fails before anything was read, also if that happens again.
     * The input stays open meanwhile.
     * @throws Exception if the test fails
     */
    @Test
    public void streamIsRetriedIfNothingWasRead() throws Exception {
        RefusingProxy proxy = server.refuseUploadRequests(3);
        assembly.addFile(Files.newInputStream(createFile().toPath()), "field");
        assembly.save(true);

        assertUploadCompletes();
        Assertions.assertEquals(3, proxy.refused.get());
        Assertions.assertEquals(SIZE, progress.get());
    }

    /**
     * A stream upload is also retried after a pause, although something was read before it.
     * @param supportsMark whether the stream can go back by itself
     * @throws Exception if the test fails
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void streamIsRetriedAfterPause(boolean supportsMark) throws Exception {
        RefusingProxy proxy = server.refuseUploadRequests(0);
        pauseDuringUpload = true;
        assembly.addFile(supportsMark ? new ByteArrayInputStream(content)
                : Files.newInputStream(createFile().toPath()), "field");
        assembly.save(true);
        await(paused::get);
        proxy.remaining.set(2);
        assembly.resumeUploads();

        assertUploadCompletes();
        Assertions.assertEquals(2, proxy.refused.get());
        Assertions.assertEquals(SIZE, progress.get());
    }

    /**
     * A stream upload is not continued at an offset which differs from its position.
     * @param offset offset told by the server
     * @throws Exception if the test fails
     */
    @ParameterizedTest
    @ValueSource(strings = {"10000", "30000"})
    public void streamIsNotContinuedAtOtherOffset(String offset) throws Exception {
        pauseDuringUpload = true;
        assembly.addFile(new ByteArrayInputStream(content), "field");
        assembly.save(true);
        await(paused::get);
        server.wrongOffsets.add(offset);
        assembly.resumeUploads();

        await(assembly.threadList::isEmpty);
        Assertions.assertNotNull(error.get());
        Assertions.assertTrue(error.get().getMessage().contains("cannot be read again"), error.get().toString());
        Assertions.assertEquals(1, server.patchRequests.get());
    }

    /**
     * An offset which is not a number is retried like other errors of the server.
     * @throws Exception if the test fails
     */
    @Test
    public void invalidOffsetIsRetried() throws Exception {
        pauseDuringUpload = true;
        assembly.addFile(createFile(), "field");
        assembly.save(true);
        await(paused::get);
        server.wrongOffsets.add("invalid");
        assembly.resumeUploads();

        assertUploadCompletes();
    }

    /**
     * A subclass can change the content of a file. Its stream is kept after a pause, and the original content of the
     * file is not sent after an error.
     * @param drop whether the connection breaks
     * @throws Exception if the test fails
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void changedContentIsKept(boolean drop) throws Exception {
        File file = createFile();
        invertContent = true;
        for (int i = 0; i < SIZE; i++) {
            content[i] = (byte) ~content[i];
        }
        if (drop) {
            server.dropConnectionOnceAfter(DROP_AFTER);
        } else {
            pauseDuringUpload = true;
        }
        assembly.addFile(file, "field");
        assembly.save(true);

        if (drop) {
            await(assembly.threadList::isEmpty);
            Assertions.assertTrue(error.get().getMessage().contains("cannot be read again"), error.get().toString());
            Assertions.assertEquals(DROP_AFTER, server.uploads.get(0).getBytes().length);
        } else {
            await(paused::get);
            assembly.resumeUploads();
            assertUploadCompletes();
        }
    }

    /**
     * A file which replaces the paused one is not read, even if its size and modification time are the same.
     * @throws Exception if the test fails
     */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    public void replacedFileIsNotRead() throws Exception {
        pauseDuringUpload = true;
        File file = createFile();
        assembly.addFile(file, "field");
        assembly.save(true);
        await(paused::get);

        File other = Files.write(directory.resolve("other.bin"), new byte[SIZE]).toFile();
        Assertions.assertTrue(other.setLastModified(file.lastModified()));
        Files.move(other.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
        assembly.resumeUploads();
        assertUploadCompletes();
    }

    /**
     * The file is not needed any more after a pause, if the server already has all of it.
     * @throws Exception if the test fails
     */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    public void fileCanBeDeletedAfterLastByte() throws Exception {
        pauseDuringUpload = true;
        pauseAfter = SIZE;
        File file = createFile();
        assembly.addFile(file, "field");
        assembly.save(true);
        await(paused::get);

        Assertions.assertTrue(file.delete());
        assembly.resumeUploads();
        assertUploadCompletes();
        Assertions.assertEquals(1, server.patchRequests.get());
        Mockito.verify(listener).onFileUploadResumed(Mockito.any());
        assertFilesClosed();
    }

    /**
     * Nothing is sent if the upload is paused again while a new uploader is opened or by the listener.
     * @param inCallback whether the listener pauses the upload
     * @throws Exception if the test fails
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void nothingIsSentAfterSecondPause(boolean inCallback) throws Exception {
        AtomicBoolean pausedAgain = new AtomicBoolean();
        assembly.tusClient = Mockito.spy(assembly.tusClient);
        if (inCallback) {
            Mockito.doAnswer(invocation -> {
                if (pausedAgain.compareAndSet(false, true)) {
                    assembly.pauseUploads();
                }
                return null;
            }).when(listener).onFileUploadResumed(Mockito.any());
        } else {
            Mockito.doAnswer(invocation -> {
                if (pausedAgain.compareAndSet(false, true)) {
                    assembly.pauseUploads();
                }
                return invocation.callRealMethod();
            }).when(assembly.tusClient).beginOrResumeUploadFromURL(Mockito.any(), Mockito.any());
        }
        pauseDuringUpload = true;
        assembly.addFile(createFile(), "field");
        assembly.save(true);
        await(paused::get);
        paused.set(false);
        assembly.resumeUploads();

        await(paused::get);
        Assertions.assertEquals(1, server.patchRequests.get());
        assembly.resumeUploads();
        assertUploadCompletes();
        Mockito.verify(listener, Mockito.times(2)).onFileUploadPaused(Mockito.any());
        Mockito.verify(listener, Mockito.times(2)).onFileUploadResumed(Mockito.any());
    }

    /**
     * The listener is not told about a pause twice, if the upload could not go on in between.
     * @throws Exception if the test fails
     */
    @Test
    public void pauseIsReportedOnceIfResumingFails() throws Exception {
        AtomicBoolean failed = new AtomicBoolean();
        assembly.tusClient = Mockito.spy(assembly.tusClient);
        Mockito.doAnswer(invocation -> {
            if (failed.compareAndSet(false, true)) {
                assembly.pauseUploads();
                throw new IOException("failed");
            }
            return invocation.callRealMethod();
        }).when(assembly.tusClient).beginOrResumeUploadFromURL(Mockito.any(), Mockito.any());
        pauseDuringUpload = true;
        assembly.addFile(createFile(), "field");
        assembly.save(true);
        await(paused::get);
        Thread thread = uploadThread.get();
        assembly.resumeUploads();

        // The upload thread sleeps until the next attempt and then waits because of the second pause.
        await(() -> failed.get() && thread.getState() == Thread.State.WAITING);
        assembly.resumeUploads();
        assertUploadCompletes();
        Mockito.verify(listener).onFileUploadPaused(Mockito.any());
        Mockito.verify(listener).onFileUploadResumed(Mockito.any());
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
        AtomicInteger finishCalls = new AtomicInteger();
        CountDownLatch cleaning = new CountDownLatch(1);
        CountDownLatch locked = new CountDownLatch(1);
        spyFirstUploader(uploader -> Mockito.doAnswer(invocation -> {
            // The first call finishes the request for the pause and fails, the second one cleans up after that.
            if (finishCalls.incrementAndGet() == 2) {
                cleaning.countDown();
                locked.await(10, TimeUnit.SECONDS);
            }
            return invocation.callRealMethod();
        }).when(uploader).finish(Mockito.anyBoolean()));
        assembly.addFile(createFile(), "field");
        assembly.save(true);

        Assertions.assertTrue(cleaning.await(10, TimeUnit.SECONDS));
        TusUploadRunnable upload = assembly.threadList.get(0);
        // The next attempt cannot notice the pause as long as the lock is held.
        synchronized (upload.lock) {
            locked.countDown();
            await(() -> upload.mustReopen);
            Assertions.assertFalse(paused.get());
            assembly.resumeUploads();
        }
        assertUploadCompletes();
        Assertions.assertFalse(paused.get());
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
        Mockito.verify(listener).onFileUploadResumed(Mockito.any());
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
        Mockito.verify(listener, Mockito.never()).onFileUploadResumed(Mockito.any());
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
     * A changed file is also noticed, if nothing was sent before the pause.
     * @throws Exception if the test fails
     */
    @Test
    public void changedFileIsNoticedBeforeFirstChunk() throws Exception {
        storeUpload();
        pauseDuringUpload = true;
        File file = createFile();
        assembly.addFile(file, "field");
        assembly.save(true);
        await(paused::get);

        Assertions.assertTrue(file.setLastModified(1000000000000L));
        assembly.resumeUploads();
        await(assembly.threadList::isEmpty);
        Assertions.assertNotNull(error.get());
        Assertions.assertTrue(error.get().getMessage().contains("file was changed"), error.get().toString());
        Assertions.assertEquals(0, server.patchRequests.get());
    }

    /**
     * Nothing is sent any more after an abort by a callback or while a new uploader is opened.
     * @param moment when the uploads are aborted
     * @throws Exception if the test fails
     */
    @ParameterizedTest
    @ValueSource(strings = {"paused", "opening", "resumed"})
    public void nothingIsSentAfterAbort(String moment) throws Exception {
        Answer<Object> abort = invocation -> {
            assembly.abortUploads();
            return null;
        };
        pauseDuringUpload = true;
        assembly.tusClient = Mockito.spy(assembly.tusClient);
        if (moment.equals("paused")) {
            Mockito.doAnswer(invocation -> {
                assembly.resumeUploads();
                paused.set(true);
                return abort.answer(invocation);
            }).when(listener).onFileUploadPaused(Mockito.any());
        } else if (moment.equals("opening")) {
            Mockito.doAnswer(invocation -> {
                abort.answer(invocation);
                return invocation.callRealMethod();
            }).when(assembly.tusClient).beginOrResumeUploadFromURL(Mockito.any(), Mockito.any());
        } else {
            Mockito.doAnswer(abort).when(listener).onFileUploadResumed(Mockito.any());
        }
        assembly.addFile(createFile(), "field");
        assembly.save(true);
        await(paused::get);
        int sent = server.uploads.get(0).getBytes().length;

        assembly.resumeUploads();
        await(assembly.threadList::isEmpty);
        Assertions.assertEquals(1, server.patchRequests.get());
        Assertions.assertEquals(sent, server.uploads.get(0).getBytes().length);
        Mockito.verify(assembly.tusClient, Mockito.times(moment.equals("paused") ? 0 : 1))
                .beginOrResumeUploadFromURL(Mockito.any(), Mockito.any());
        Mockito.verify(listener, Mockito.times(moment.equals("resumed") ? 1 : 0)).onFileUploadResumed(Mockito.any());
    }

    /**
     * An error during cleanup does not prevent the retry of the first error.
     * @throws Exception if the test fails
     */
    @Test
    public void cleanupErrorDoesNotPreventRetry() throws Exception {
        failCleanup(true);
        assembly.addFile(createFile(), "field");
        assembly.save(true);

        assertUploadCompletes();
    }

    /**
     * The listener gets the first error and not the one of the cleanup.
     * @throws Exception if the test fails
     */
    @Test
    public void cleanupErrorDoesNotReplaceFirstError() throws Exception {
        failCleanup(true);
        assembly.addFile(new ByteArrayInputStream(content), "field");
        assembly.save(true);

        await(assembly.threadList::isEmpty);
        Assertions.assertTrue(error.get().getMessage().contains("first error"), error.get().toString());
    }

    /**
     * The listener gets no error of the cleanup after an abort.
     * @throws Exception if the test fails
     */
    @Test
    public void cleanupErrorIsNotReportedAfterAbort() throws Exception {
        failCleanup(false);
        Mockito.doAnswer(invocation -> {
            if (pauseRequested.compareAndSet(false, true)) {
                assembly.abortUploads();
            }
            return null;
        }).when(listener).onFileUploadProgress(Mockito.anyLong(), Mockito.anyLong());
        assembly.addFile(createFile(), "field");
        assembly.save(true);

        await(() -> pauseRequested.get() && assembly.threadList.isEmpty());
        // The interrupted upload does not report the abort again.
        Assertions.assertEquals(1, errors.size(), errors.toString());
        Assertions.assertEquals("Uploads aborted", errors.get(0).getMessage());
    }

    /**
     * An abort before the uploads have started keeps them from starting, and the Assembly can be saved again.
     * @throws Exception if the test fails
     */
    @Test
    public void abortBeforeUploadsStart() throws Exception {
        abortWhileOpening = true;
        assembly.addFile(createFile(), "field");
        assembly.addFile(createFile(), "field2");
        assembly.save(true);

        Assertions.assertTrue(assembly.threadList.isEmpty());
        Assertions.assertTrue(server.uploads.isEmpty());
        assertFilesClosed();
        Assertions.assertEquals(1, errors.size(), errors.toString());
        Assertions.assertEquals("Uploads aborted", errors.get(0).getMessage());

        // The listener is known now, but hears about the next abort only once as well.
        assembly.save(true);
        Assertions.assertTrue(server.uploads.isEmpty());
        Assertions.assertEquals(2, errors.size(), errors.toString());

        abortWhileOpening = false;
        assembly.save(true);
        await(() -> server.uploads.size() == 2 && assembly.threadList.isEmpty());
        Assertions.assertEquals(2, errors.size(), errors.toString());
    }

    /**
     * A subclass can keep the prepared uploads and start them later.
     * @throws Exception if the test fails
     */
    @Test
    public void saveKeepsUploadsOfSubclass() throws Exception {
        assembly = new Assembly(new Transloadit("KEY", "SECRET", server.getUrl())) {
            @Override
            protected void uploadTusFiles() {
                // Started later.
            }
        };
        assembly.addFile(new ByteArrayInputStream(content), "field");
        assembly.save(true);

        Assertions.assertEquals(1, assembly.uploads.size());
    }

    /**
     * An abort while the Assembly is being saved again stops the uploads of the earlier save() at once.
     * @throws Exception if the test fails
     */
    @Test
    public void earlyAbortStopsEarlierUploads() throws Exception {
        pauseDuringUpload = true;
        assembly.addFile(createFile(), "field");
        assembly.save(true);
        await(paused::get);

        TusUploadRunnable earlier = assembly.threadList.get(0);
        AtomicBoolean isStopped = new AtomicBoolean();
        abortWhileOpening = true;
        afterAbort = () -> {
            try {
                await(() -> !assembly.threadList.contains(earlier));
                isStopped.set(true);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        assembly.save(true);

        Assertions.assertTrue(isStopped.get());
        Assertions.assertEquals(1, errors.size(), errors.toString());
        assertFilesClosed();
    }

    /**
     * An abort is also reported if a subclass starts the uploads in its own way.
     * @throws Exception if the test fails
     */
    @Test
    public void abortInOverriddenUploadIsReported() throws Exception {
        assembly = new Assembly(new Transloadit("KEY", "SECRET", server.getUrl())) {
            @Override
            protected void uploadTusFiles() {
                abortUploads();
            }
        };
        assembly.setRunnableAssemblyListener(listener);
        assembly.addFile(new ByteArrayInputStream(content), "field");
        assembly.save(true);

        Assertions.assertEquals(1, errors.size(), errors.toString());
        Assertions.assertEquals("Uploads aborted", errors.get(0).getMessage());
        Assertions.assertTrue(assembly.uploads.isEmpty());
    }

    /**
     * An aborted Assembly never gets its files, so save() does not wait for it.
     * @throws Exception if the test fails
     */
    @Test
    @Timeout(20)
    public void saveDoesNotWaitAfterEarlyAbort() throws Exception {
        abortWhileOpening = true;
        assembly.assemblyListener = null;
        assembly.shouldWaitForCompletion = true;
        assembly.addFile(createFile(), "field");

        Assertions.assertNotNull(assembly.save(true));
        Assertions.assertTrue(server.uploads.isEmpty());
    }

    /**
     * If files are missing because of an abort during the upload, save() stops waiting.
     * @throws Exception if the test fails
     */
    @Test
    @Timeout(20)
    public void saveStopsWaitingAfterAbort() throws Exception {
        abortDuringUpload = true;
        assembly.assemblyListener = null;
        assembly.shouldWaitForCompletion = true;
        assembly.addFile(createFile(), "field");

        Assertions.assertFalse(assembly.save(true).isFinished());
        Assertions.assertTrue(server.uploads.get(0).getBytes().length < SIZE);
    }

    /**
     * If files are missing because of an abort, the connection for events is closed without another error.
     * @param isEarly whether the uploads are aborted before they start
     * @throws Exception if the test fails
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void abortClosesUpdateStream(boolean isEarly) throws Exception {
        server.finishUpdates = new CountDownLatch(1);
        abortDuringUpload = !isEarly;
        abortWhileOpening = isEarly;
        // Aborts only while the connection is open.
        beforeAbort = () -> awaitUnchecked(() -> server.openUpdateStreams.get() == 1);
        assembly.shouldWaitForCompletion = true;
        assembly.addFile(createFile(), "field");
        assembly.save(true);

        await(() -> errors.size() == 1 && server.openUpdateStreams.get() == 0);
        // It does not connect again.
        Thread.sleep(1500);
        Assertions.assertEquals(0, server.openUpdateStreams.get());
        Assertions.assertEquals(1, server.clientHeaders.stream().filter(h -> h.startsWith("updates")).count());
        Assertions.assertEquals(1, errors.size(), errors.toString());
        Mockito.verify(listener, Mockito.never()).onAssemblyFinished(Mockito.any());
    }

    /**
     * If an upload fails, a save() which waits for the Assembly throws the error.
     * @throws Exception if the test fails
     */
    @Test
    @Timeout(20)
    public void waitingSaveThrowsUploadError() throws Exception {
        setStoredAddress(new URL(server.getUrl() + "/files/0"));
        server.offsetFailures.add(403);
        assembly.assemblyListener = null;
        assembly.shouldWaitForCompletion = true;
        assembly.addFile(createFile(), "field");

        RequestException failure = Assertions.assertThrows(RequestException.class, () -> assembly.save(true));
        Assertions.assertTrue(failure.getCause() instanceof ProtocolException, failure.toString());
    }

    /**
     * If an upload fails, the connection for events is closed, and the listener gets one error.
     * @throws Exception if the test fails
     */
    @Test
    public void uploadErrorClosesUpdateStream() throws Exception {
        server.finishUpdates = new CountDownLatch(1);
        setStoredAddress(new URL(server.getUrl() + "/files/0"));
        server.offsetFailures.add(403);
        server.beforeOffset = () -> awaitUnchecked(() -> server.openUpdateStreams.get() == 1);
        assembly.shouldWaitForCompletion = true;
        assembly.addFile(createFile(), "field");
        assembly.save(true);

        await(() -> errors.size() == 1 && assembly.threadList.isEmpty());
        Thread.sleep(1500);
        Assertions.assertEquals(0, server.openUpdateStreams.get());
        Assertions.assertEquals(1, errors.size(), errors.toString());
    }

    /**
     * An abort ends the thread for events, even if it is just waiting to connect again.
     * @throws Exception if the test fails
     */
    @Test
    public void abortEndsReconnecting() throws Exception {
        server.refuseUpdates = true;
        abortDuringUpload = true;
        beforeAbort = () -> awaitUnchecked(() -> server.clientHeaders.stream()
                .filter(h -> h.startsWith("updates")).count() >= 2);
        Set<Thread> before = Thread.getAllStackTraces().keySet();
        assembly.shouldWaitForCompletion = true;
        assembly.addFile(createFile(), "field");
        assembly.save(true);

        await(() -> errors.size() == 1);
        await(() -> Thread.getAllStackTraces().entrySet().stream().noneMatch(entry -> !before.contains(entry.getKey())
                && Arrays.stream(entry.getValue()).anyMatch(e -> e.getClassName().endsWith("EventsourceRunnable"))));
        Assertions.assertEquals(1, errors.size(), errors.toString());
    }

    /**
     * An abort after all files were uploaded does not end the events of the Assembly.
     * @throws Exception if the test fails
     */
    @Test
    public void abortAfterUploadsKeepsUpdateStream() throws Exception {
        server.finishUpdates = new CountDownLatch(1);
        assembly.shouldWaitForCompletion = true;
        assembly.addFile(createFile(), "field");
        assembly.save(true);
        await(() -> server.openUpdateStreams.get() == 1 && assembly.threadList.isEmpty());

        assembly.abortUploads();
        server.finishUpdates.countDown();
        Mockito.verify(listener, Mockito.timeout(10000)).onAssemblyFinished(Mockito.any());
    }

    /**
     * An early abort also closes the file of an upload which a subclass has created.
     * @throws Exception if the test fails
     */
    @Test
    public void earlyAbortClosesPlainUpload() throws Exception {
        returnPlainUpload = true;
        abortWhileOpening = true;
        assembly.addFile(createFile(), "field");
        assembly.save(true);

        assertFilesClosed();
    }

    /**
     * Uploads prepared by a failed save() are closed and not started by the next one. An abort is still reported.
     * @throws Exception if the test fails
     */
    @Test
    public void failedSaveLeavesNoUploads() throws Exception {
        abortWhileOpening = true;
        assembly.addFile(createFile(), "a");
        assembly.addFile(new File("does-not-exist"), "b");

        Assertions.assertThrows(LocalOperationException.class, () -> assembly.save(true));
        Assertions.assertTrue(assembly.uploads.isEmpty());
        assertFilesClosed();
        Assertions.assertEquals(1, errors.size(), errors.toString());

        // Errors which are not declared are cleaned up as well.
        abortWhileOpening = false;
        assembly.addFile(createFile(), "b");
        assembly.setMaxParallelUploads(0);
        Assertions.assertThrows(IllegalArgumentException.class, () -> assembly.save(true));
        Assertions.assertTrue(assembly.uploads.isEmpty());
        assertFilesClosed();
        assembly.setMaxParallelUploads(1);

        assembly.removeFile("a");
        assembly.addFile(createFile(), "b");
        error.set(null);
        assembly.save(true);
        assertUploadCompletes();
    }

    /**
     * A listener can save the Assembly again when it hears about an early abort.
     * @throws Exception if the test fails
     */
    @Test
    public void listenerCanSaveAgainAfterEarlyAbort() throws Exception {
        abortWhileOpening = true;
        Mockito.doAnswer(invocation -> {
            errors.add(invocation.getArgument(0));
            if (abortWhileOpening) {
                abortWhileOpening = false;
                assembly.save(true);
            }
            return null;
        }).when(listener).onError(Mockito.any());
        assembly.addFile(createFile(), "field");
        assembly.save(true);

        await(() -> server.uploads.size() == 1 && assembly.threadList.isEmpty());
        Assertions.assertEquals(1, errors.size(), errors.toString());
    }

    /**
     * An abort before save() does not affect the uploads of a later save().
     * @throws Exception if the test fails
     */
    @Test
    public void abortBeforeSaveHasNoEffect() throws Exception {
        assembly.abortUploads();
        assembly.addFile(createFile(), "field");
        assembly.save(true);

        assertUploadCompletes();
    }

    /**
     * An abort while the uploads are being started does not make save() fail and leaves no upload behind.
     * @throws Exception if the test fails
     */
    @Test
    public void abortWhileUploadsStart() throws Exception {
        for (int i = 0; i < 50; i++) {
            assembly.addFile(createFile(), "field" + i);
        }
        AtomicBoolean isSaved = new AtomicBoolean();
        Thread aborter = new Thread(() -> {
            boolean isStarted = false;
            while (!isSaved.get() && !isStarted) {
                synchronized (assembly.threadList) {
                    isStarted = !assembly.threadList.isEmpty();
                }
            }
            assembly.abortUploads();
        });
        aborter.start();
        try {
            assembly.save(true);
        } finally {
            isSaved.set(true);
            aborter.join();
        }

        await(assembly.threadList::isEmpty);
        awaitFilesClosed();
        Assertions.assertEquals(1, errors.size(), errors.toString());
    }

    /**
     * An abort also ends uploads if a callback clears the interrupt flag of the upload thread.
     * @param whilePaused whether the upload is aborted by the callback for a pause
     * @throws Exception if the test fails
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void abortDoesNotNeedInterrupt(boolean whilePaused) throws Exception {
        Answer<Object> abort = invocation -> {
            assembly.abortUploads();
            Thread.interrupted();
            return null;
        };
        if (whilePaused) {
            pauseDuringUpload = true;
            Mockito.doAnswer(abort).when(listener).onFileUploadPaused(Mockito.any());
        } else {
            Mockito.doAnswer(abort).when(listener).onFileUploadProgress(Mockito.anyLong(), Mockito.anyLong());
        }
        assembly.addFile(createFile(), "field");
        assembly.save(true);

        await(assembly.threadList::isEmpty);
        Assertions.assertTrue(server.uploads.get(0).getBytes().length < SIZE);
        Assertions.assertEquals(1, errors.size(), errors.toString());
    }

    /**
     * A paused upload ends as soon as it is told about an abort.
     * @throws Exception if the test fails
     */
    @Test
    public void abortWakesPausedUpload() throws Exception {
        pauseDuringUpload = true;
        assembly.addFile(createFile(), "field");
        assembly.save(true);
        await(() -> paused.get() && uploadThread.get().getState() == Thread.State.WAITING);

        assembly.threadList.get(0).setAborted();
        await(assembly.threadList::isEmpty);
        Assertions.assertTrue(errors.isEmpty(), errors.toString());
    }

    /**
     * The listener gets one error, if two uploads fail at the same moment.
     * @throws Exception if the test fails
     */
    @Test
    public void simultaneousFailuresAreReportedOnce() throws Exception {
        failures = new CyclicBarrier(2);
        storeUpload();
        server.offsetFailures.add(403);
        server.offsetFailures.add(403);
        assembly.addFile(createFile(), "a");
        assembly.addFile(createFile(), "b");
        assembly.save(true);

        await(assembly.threadList::isEmpty);
        Assertions.assertEquals(1, errors.size(), errors.toString());
        Assertions.assertTrue(error.get().getMessage().contains("403"), error.get().toString());
    }

    /**
     * A stream which has more bytes than declared is not complete, if it is paused at its declared size.
     * @throws Exception if the test fails
     */
    @Test
    public void pausedStreamWithMoreBytesIsReported() throws Exception {
        pauseDuringUpload = true;
        assembly.addFile(new ByteArrayInputStream(content) {
            @Override
            public synchronized int available() {
                return PAUSE_AFTER;
            }
        }, "field");
        assembly.save(true);
        await(paused::get);
        assembly.resumeUploads();

        await(assembly.threadList::isEmpty);
        Assertions.assertEquals(1, errors.size(), errors.toString());
        Assertions.assertTrue(error.get().getMessage().contains("is incomplete"), error.get().toString());
        Mockito.verify(listener, Mockito.never()).onFileUploadResumed(Mockito.any());
    }

    /**
     * A chunk which is sent during an abort is not reported as progress any more.
     * @throws Exception if the test fails
     */
    @Test
    public void noProgressIsReportedAfterAbort() throws Exception {
        spyFirstUploader(uploader -> Mockito.doAnswer(invocation -> {
            Object sent = invocation.callRealMethod();
            assembly.abortUploads();
            return sent;
        }).when(uploader).uploadChunk());
        assembly.addFile(createFile(), "field");
        assembly.save(true);

        await(assembly.threadList::isEmpty);
        Assertions.assertEquals(1, errors.size(), errors.toString());
        Mockito.verify(listener, Mockito.never()).onFileUploadProgress(Mockito.anyLong(), Mockito.anyLong());
    }

    /**
     * An upload which ends before its declared size is an error, and its address is kept.
     * @param isStream whether an input stream is uploaded
     * @throws Exception if the test fails
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void tooShortInputIsReported(boolean isStream) throws Exception {
        declaredSize = SIZE + 1;
        AtomicInteger removed = new AtomicInteger();
        assembly.setTusURLStore(new SynchronizedURLStore() {
            @Override
            public synchronized void remove(String fingerprint) {
                removed.incrementAndGet();
            }
        });
        if (isStream) {
            assembly.addFile(new ByteArrayInputStream(content) {
                @Override
                public synchronized int available() {
                    return declaredSize;
                }
            }, "field");
        } else {
            assembly.addFile(createFile(), "field");
        }
        assembly.save(true);

        await(assembly.threadList::isEmpty);
        Assertions.assertEquals(1, errors.size(), errors.toString());
        Assertions.assertTrue(error.get().getMessage().contains("is incomplete"), error.get().toString());
        // The address of a stream cannot be used again.
        Assertions.assertEquals(isStream ? 1 : 0, removed.get());
        Assertions.assertEquals(1, server.patchRequests.get());
    }

    /**
     * An upload continues at the exact offset, although its input skips fewer bytes than requested.
     * @throws Exception if the test fails
     */
    @Test
    public void shortSkipsAreRepeated() throws Exception {
        storeUpload();
        invertContent = true;
        File file = createFile();
        for (int i = 2 * PAUSE_AFTER; i < SIZE; i++) {
            content[i] = (byte) ~content[i];
        }
        assembly.addFile(file, "field");
        assembly.save(true);

        assertUploadCompletes();
    }

    /**
     * An upload fails, if its input ends before the offset of the server.
     * @throws Exception if the test fails
     */
    @Test
    public void skippingBeyondEndFails() throws Exception {
        RequestInputStream input = new RequestInputStream(new ByteArrayInputStream(new byte[10]));
        Assertions.assertEquals(10, input.skip(10));
        Assertions.assertEquals(0, input.skip(-1));
        Assertions.assertThrows(EOFException.class, () -> input.skip(1));
    }

    /**
     * Nothing is sent, if the server already has the whole file at the start or after a broken connection.
     * @param drop whether the connection breaks after the last byte
     * @throws Exception if the test fails
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void completeUploadIsNotSentAgain(boolean drop) throws Exception {
        if (drop) {
            server.dropConnectionOnceAfter(SIZE);
        } else {
            LocalTusServer.Upload stored = new LocalTusServer.Upload("");
            stored.write(content, SIZE);
            setStoredAddress(new URL(server.getUrl() + "/files/" + server.add(stored)));
        }
        assembly.addFile(createFile(), "field");
        assembly.save(true);

        assertUploadCompletes();
        Assertions.assertEquals(drop ? 1 : 0, server.patchRequests.get());
        Assertions.assertEquals(SIZE, progress.get());
        assertFilesClosed();
    }

    /**
     * The listener gets an error, if the first offset is not a number.
     * @throws Exception if the test fails
     */
    @Test
    public void invalidFirstOffsetIsReported() throws Exception {
        storeUpload();
        server.wrongOffsets.add("invalid");
        assembly.addFile(createFile(), "field");
        assembly.save(true);

        await(assembly.threadList::isEmpty);
        Assertions.assertEquals(1, errors.size(), errors.toString());
        Assertions.assertTrue(error.get().getMessage().contains("invalid offset"), error.get().toString());
    }

    /**
     * An input is closed, if reading it fails for good.
     * @throws Exception if the test fails
     */
    @Test
    public void unreadableStreamIsClosed() throws Exception {
        AtomicBoolean closed = new AtomicBoolean();
        assembly.addFile(new FilterInputStream(new ByteArrayInputStream(content)) {
            @Override
            public int read(byte[] buffer, int offset, int length) throws IOException {
                throw new IOException("unreadable");
            }

            @Override
            public void close() {
                closed.set(true);
            }
        }, "field");
        assembly.save(true);

        await(assembly.threadList::isEmpty);
        Assertions.assertTrue(error.get().getMessage().contains("unreadable"), error.get().toString());
        Assertions.assertTrue(closed.get());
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
     * A waiting upload is not started any more, if the thread of an aborted upload takes it from the queue.
     * @throws Exception if the test fails
     */
    @Test
    public void abortedUploadIsNotStarted() throws Exception {
        assembly.setRunnableAssemblyListener(listener);
        assembly.addFile(createFile(), "field");
        assembly.processTusFiles(server.getUrl() + "/assemblies/1", server.getUrl() + "/files");
        TusUploadRunnable upload = new TusUploadRunnable(assembly.tusClient, assembly.uploads.get(0), 0, assembly);

        upload.setAborted();
        upload.run();

        Assertions.assertTrue(server.uploads.isEmpty());
        assertFilesClosed();
        Assertions.assertTrue(errors.isEmpty(), errors.toString());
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

        TusUploadRunnable queued = assembly.threadList.get(1);
        assembly.abortUploads();
        await(() -> !assembly.threadList.contains(queued));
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
        storeUpload();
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

    /**
     * Lets the first uploader fail with an error, which cannot be retried, when it is finished.
     * @param failChunk whether sending the first chunk fails before that
     */
    private void failCleanup(boolean failChunk) throws Exception {
        spyFirstUploader(uploader -> {
            if (failChunk) {
                Mockito.doAnswer(invocation -> {
                    // Something was read, but the server did not get it.
                    invocation.callRealMethod();
                    throw new IOException("first error");
                }).when(uploader).uploadChunk();
            }
            Mockito.doThrow(new ProtocolException("cleanup error")).when(uploader).finish(Mockito.anyBoolean());
        });
    }

    private interface Stubbing {
        void apply(TusUploader uploader) throws Exception;
    }

    private void spyFirstUploader(Stubbing stubbing) throws Exception {
        assembly.tusClient = Mockito.spy(assembly.tusClient);
        Mockito.doAnswer(invocation -> {
            TusUploader uploader = Mockito.spy((TusUploader) invocation.callRealMethod());
            stubbing.apply(uploader);
            return uploader;
        }).when(assembly.tusClient).resumeOrCreateUpload(Mockito.any());
    }

    private static class InvertedInputStream extends FilterInputStream {
        InvertedInputStream(InputStream input) {
            super(input);
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int read = super.read(buffer, offset, length);
            for (int i = offset; i < offset + read; i++) {
                buffer[i] = (byte) ~buffer[i];
            }
            return read;
        }

        @Override
        public long skip(long count) throws IOException {
            return super.skip(Math.min(count, 1000));
        }
    }

    /**
     * Adds an upload to the server, which is continued by the next upload of the Assembly.
     */
    private void storeUpload() throws IOException {
        LocalTusServer.Upload stored = new LocalTusServer.Upload("");
        stored.write(content, 2 * PAUSE_AFTER);
        setStoredAddress(new URL(server.getUrl() + "/files/" + server.add(stored)));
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

    private static void awaitUnchecked(BooleanSupplier condition) {
        try {
            await(condition);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long end = System.currentTimeMillis() + 10000;
        while (!condition.getAsBoolean()) {
            Assertions.assertTrue(System.currentTimeMillis() < end, "timed out");
            Thread.sleep(10);
        }
    }
}
