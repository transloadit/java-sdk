package com.transloadit.sdk;

import com.transloadit.sdk.exceptions.LocalOperationException;
import io.tus.java.client.TusURLStore;
import io.tus.java.client.TusUpload;
import io.tus.java.client.TusUploader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/**
 * Checks against a local server which uploads are continued, if Assemblies share a store for upload addresses.
 */
public class UploadStoreTest {
    private static final int SIZE = 200000;

    @TempDir
    Path directory;

    private final byte[] content = new byte[SIZE];
    private final Map<String, URL> addresses = new ConcurrentHashMap<String, URL>();
    private final TusURLStore store = new TusURLStore() {
        @Override
        public void set(String fingerprint, URL url) {
            addresses.put(fingerprint, url);
        }

        @Override
        public URL get(String fingerprint) {
            return addresses.get(fingerprint);
        }

        @Override
        public void remove(String fingerprint) {
            addresses.remove(fingerprint);
        }
    };
    private LocalTusServer server;
    private File file;

    /**
     * Starts the server and creates the file.
     * @throws IOException if the server cannot be started.
     */
    @BeforeEach
    public void setUp() throws IOException {
        new Random(1).nextBytes(content);
        file = Files.write(directory.resolve("upload.bin"), content).toFile();
        server = new LocalTusServer();
    }

    /**
     * Stops the server.
     */
    @AfterEach
    public void tearDown() {
        server.close();
    }

    /**
     * Each Assembly gets its own upload of the same file.
     * @throws Exception if the test fails
     */
    @Test
    public void secondAssemblyGetsItsFile() throws Exception {
        Assembly first = newAssembly();
        first.addFile(file, "field");
        String firstUrl = first.save(true).getSslUrl();
        awaitUploads(first);
        Assembly second = newAssembly();
        second.addFile(file, "field");
        String secondUrl = second.save(true).getSslUrl();
        awaitUploads(second);

        Assertions.assertEquals(2, server.uploads.size());
        assertUpload(0, firstUrl, "field");
        assertUpload(1, secondUrl, "field");
    }

    /**
     * Uploads name the SDK in each request, also when they continue after a broken connection. Other headers are kept.
     * @throws Exception if the test fails
     */
    @Test
    public void uploadsNameTheSdk() throws Exception {
        server.dropConnectionOnceAfter(SIZE / 2);
        Assembly assembly = newAssembly();
        Map<String, String> headers = new HashMap<String, String>();
        headers.put("X-Other", "value");
        headers.put("transloadit-client", "old");
        assembly.tusClient.setHeaders(headers);
        assembly.addFile(file, "field");
        String url = assembly.save(true).getSslUrl();
        awaitUploads(assembly);

        assertUpload(0, url, "field");
        String version = " " + assembly.transloadit.getVersionInfo();
        Assertions.assertEquals(new HashSet<String>(Arrays.asList("POST" + version, "HEAD" + version, "PATCH" + version)),
                new HashSet<String>(server.clientHeaders));
        Assertions.assertEquals("value", assembly.tusClient.getHeaders().get("X-Other"));
    }

    /**
     * The request for the update stream names the SDK.
     * @throws Exception if the test fails
     */
    @Test
    public void updateStreamNamesTheSdk() throws Exception {
        Assembly assembly = newAssembly();
        AssemblyListener listener = Mockito.mock(AssemblyListener.class);
        assembly.setAssemblyListener(listener);
        assembly.save(false);
        // The listener stops only after this event, so the server has to stay up until then.
        Mockito.verify(listener, Mockito.timeout(10000)).onAssemblyFinished(Mockito.any());

        Assertions.assertEquals("updates " + assembly.transloadit.getVersionInfo(), server.clientHeaders.get(0));
    }

    /**
     * An address stored by an older version, whose fingerprint is only path and size, is not used.
     * @throws Exception if the test fails
     */
    @Test
    public void addressOfOlderVersionIsIgnored() throws Exception {
        String oldFingerprint = file.getAbsolutePath() + "-" + SIZE;
        addresses.put(oldFingerprint, new URL(server.getUrl() + "/files/0"));
        server.uploads.add(new LocalTusServer.Upload("assembly_url b2xk"));
        Assembly assembly = newAssembly();
        assembly.addFile(file, "field");
        String url = assembly.save(true).getSslUrl();
        awaitUploads(assembly);

        Assertions.assertEquals(0, server.uploads.get(0).getBytes().length);
        assertUpload(1, url, "field");
    }

    /**
     * The same file can be added to two fields of an Assembly.
     * @throws Exception if the test fails
     */
    @Test
    public void sameFileInTwoFields() throws Exception {
        Assembly assembly = newAssembly();
        assembly.addFile(file, "a");
        assembly.addFile(file, "b");
        String url = assembly.save(true).getSslUrl();
        awaitUploads(assembly);

        Assertions.assertEquals(2, server.uploads.size());
        String firstField = server.uploads.get(0).getMetadata("fieldname");
        assertUpload(0, url, firstField);
        assertUpload(1, url, firstField.equals("a") ? "b" : "a");
    }

    /**
     * Stored addresses are removed once the upload has succeeded.
     * @throws Exception if the test fails
     */
    @Test
    public void addressIsRemovedAfterSuccess() throws Exception {
        Assembly assembly = newAssembly();
        assembly.addFile(file, "field");
        assembly.addFile(Files.newInputStream(file.toPath()), "stream");
        assembly.save(true);
        awaitUploads(assembly);

        Assertions.assertEquals(2, server.uploads.size());
        Assertions.assertTrue(addresses.isEmpty(), addresses.toString());
    }

    /**
     * An interrupted upload is continued for the same Assembly.
     * @throws Exception if the test fails
     */
    @Test
    public void sameAssemblyContinuesUpload() throws Exception {
        Assembly interrupted = newAssembly();
        interrupted.assemblyListener = listenerAt(50000, interrupted::abortUploads);
        interrupted.addFile(file, "field");
        String url = interrupted.save(true).getSslUrl();
        awaitUploads(interrupted);
        int offset = server.uploads.get(0).getBytes().length;
        Assertions.assertTrue(offset > 0 && offset < SIZE, "offset " + offset);

        AtomicLong progress = new AtomicLong();
        Assembly continued = newAssembly();
        continued.assemblyListener = Mockito.mock(AssemblyListener.class);
        Mockito.doAnswer(invocation -> {
            progress.set(invocation.getArgument(0));
            return null;
        }).when(continued.assemblyListener).onFileUploadProgress(Mockito.anyLong(), Mockito.anyLong());
        continued.setAssemblyId(interrupted.getClientSideGeneratedAssemblyID());
        continued.addFile(file, "field");
        continued.save(true);
        awaitUploads(continued);

        Assertions.assertEquals(1, server.uploads.size());
        assertUpload(0, url, "field");
        Assertions.assertEquals(SIZE, progress.get());
    }

    /**
     * Saving an Assembly again after an abort only uploads what is missing, and counts progress from the start.
     * @throws Exception if the test fails
     */
    @Test
    public void savingAgainKeepsCompleteFiles() throws Exception {
        AtomicLong progress = new AtomicLong();
        Assembly assembly = newAssembly();
        assembly.setMaxParallelUploads(1);
        assembly.assemblyListener = listenerAt(SIZE + 50000, assembly::abortUploads);
        assembly.addFile(file, "a");
        assembly.addFile(file, "b");
        String url = assembly.save(true).getSslUrl();
        awaitUploads(assembly);
        Assertions.assertEquals(2, server.uploads.size());

        assembly.assemblyListener = Mockito.mock(AssemblyListener.class);
        Mockito.doAnswer(invocation -> {
            progress.set(invocation.getArgument(0));
            return null;
        }).when(assembly.assemblyListener).onFileUploadProgress(Mockito.anyLong(), Mockito.anyLong());
        assembly.save(true);
        awaitUploads(assembly);

        Assertions.assertEquals(2, server.uploads.size());
        String firstField = server.uploads.get(0).getMetadata("fieldname");
        assertUpload(0, url, firstField);
        assertUpload(1, url, firstField.equals("a") ? "b" : "a");
        Assertions.assertEquals(2 * SIZE, progress.get());
        Assertions.assertTrue(addresses.isEmpty(), addresses.toString());
    }

    /**
     * An interrupted upload is not continued, if the file was changed since then.
     * @throws Exception if the test fails
     */
    @Test
    public void changedFileIsUploadedFromStart() throws Exception {
        Assembly interrupted = newAssembly();
        interrupted.assemblyListener = listenerAt(50000, interrupted::abortUploads);
        interrupted.addFile(file, "field");
        interrupted.save(true);
        awaitUploads(interrupted);

        new Random(2).nextBytes(content);
        Files.write(file.toPath(), content);
        Assertions.assertTrue(file.setLastModified(1000000000000L));
        Assembly changed = newAssembly();
        changed.setAssemblyId(interrupted.getClientSideGeneratedAssemblyID());
        changed.addFile(file, "field");
        String url = changed.save(true).getSslUrl();
        awaitUploads(changed);

        Assertions.assertEquals(2, server.uploads.size());
        assertUpload(1, url, "field");
    }

    /**
     * A stream which replaces an interrupted one of the same size does not continue its upload.
     * @throws Exception if the test fails
     */
    @Test
    public void replacedStreamIsUploadedFromStart() throws Exception {
        Assembly assembly = newAssembly();
        assembly.assemblyListener = listenerAt(50000, assembly::abortUploads);
        assembly.addFile(new ByteArrayInputStream(content.clone()), "field");
        String url = assembly.save(true).getSslUrl();
        awaitUploads(assembly);

        new Random(2).nextBytes(content);
        assembly.assemblyListener = null;
        assembly.addFile(new ByteArrayInputStream(content), "field");
        Assertions.assertEquals(url, assembly.save(true).getSslUrl());
        awaitUploads(assembly);

        Assertions.assertEquals(2, server.uploads.size());
        assertUpload(1, url, "field");
    }

    /**
     * The rest of a stream is not uploaded as if it was the whole one, if the Assembly is saved again.
     * @throws Exception if the test fails
     */
    @Test
    public void readStreamIsNotSavedAgain() throws Exception {
        Assembly assembly = newAssembly();
        assembly.assemblyListener = listenerAt(50000, assembly::abortUploads);
        ByteArrayInputStream stream = new ByteArrayInputStream(content);
        assembly.addFile(stream, "field");
        String url = assembly.save(true).getSslUrl();
        awaitUploads(assembly);

        LocalOperationException error = Assertions.assertThrows(LocalOperationException.class,
                () -> assembly.save(true));
        Assertions.assertTrue(error.getMessage().contains("field"), error.getMessage());
        Assertions.assertEquals(1, server.uploads.size());

        // The same stream can be added again after it was reset.
        stream.reset();
        assembly.addFile(stream, "field");
        assembly.save(true);
        awaitUploads(assembly);
        assertUpload(1, url, "field");
    }

    /**
     * The address of a stream is not kept after an abort, because nothing can use it.
     * @throws Exception if the test fails
     */
    @Test
    public void addressOfAbortedStreamIsRemoved() throws Exception {
        Assembly assembly = newAssembly();
        assembly.assemblyListener = listenerAt(50000, assembly::abortUploads);
        assembly.addFile(new ByteArrayInputStream(content), "field");
        assembly.save(true);
        awaitUploads(assembly);

        Assertions.assertEquals(1, server.uploads.size());
        Assertions.assertTrue(addresses.isEmpty(), addresses.toString());
    }

    /**
     * An aborted upload, which ends only after the Assembly was saved again, does not count for the new uploads.
     * @throws Exception if the test fails
     */
    @Test
    public void lateUploadDoesNotCountForNextSave() throws Exception {
        CountDownLatch finishing = new CountDownLatch(1);
        CountDownLatch savedAgain = new CountDownLatch(1);
        AtomicBoolean isFirst = new AtomicBoolean(true);
        Assembly assembly = newAssembly();
        assembly.assemblyListener = Mockito.mock(AssemblyListener.class);
        assembly.tusClient = Mockito.spy(assembly.tusClient);
        Mockito.doAnswer(invocation -> {
            if (!isFirst.compareAndSet(true, false)) {
                // The second upload of the file fails, so its address is still needed.
                throw new IOException("failed");
            }
            TusUploader uploader = Mockito.spy((TusUploader) invocation.callRealMethod());
            Mockito.doAnswer(finish -> {
                finish.callRealMethod();
                finishing.countDown();
                awaitUninterruptibly(savedAgain);
                return null;
            }).when(uploader).finish();
            return uploader;
        }).when(assembly.tusClient).resumeOrCreateUpload(Mockito.any());
        assembly.addFile(file, "field");
        assembly.save(true);
        Assertions.assertTrue(finishing.await(10, TimeUnit.SECONDS));
        TusUploadRunnable late = assembly.threadList.get(0);
        assembly.abortUploads();
        assembly.save(true);
        await(() -> assembly.threadList.size() == 1);
        savedAgain.countDown();
        await(() -> !assembly.threadList.contains(late));

        Assertions.assertEquals(1, addresses.size());
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        long end = System.currentTimeMillis() + 10000;
        while (System.currentTimeMillis() < end) {
            try {
                latch.await(10, TimeUnit.SECONDS);
                return;
            } catch (InterruptedException e) {
                // The upload thread was aborted, but is still busy.
            }
        }
    }

    /**
     * The default store keeps every address, if several threads use it at the same time.
     * @throws Exception if the test fails
     */
    @Test
    public void defaultStoreIsThreadSafe() throws Exception {
        Field field = Assembly.class.getDeclaredField("tusURLStore");
        field.setAccessible(true);
        TusURLStore defaultStore = (TusURLStore) field.get(new Assembly(new Transloadit("KEY", "SECRET")));
        URL url = new URL(server.getUrl());
        int count = 100000;
        ExecutorService threads = Executors.newFixedThreadPool(8);
        for (int i = 0; i < 8; i++) {
            int thread = i;
            threads.execute(() -> {
                for (int j = thread; j < count; j += 8) {
                    defaultStore.set("upload" + j, url);
                }
            });
        }
        threads.shutdown();
        Assertions.assertTrue(threads.awaitTermination(30, TimeUnit.SECONDS));
        for (int j = 0; j < count; j++) {
            Assertions.assertEquals(url, defaultStore.get("upload" + j));
        }
    }

    /**
     * Different files and streams have different fingerprints, even if their names contain the separators.
     * @throws Exception if the test fails
     */
    @Test
    public void fingerprintsDoNotCollide() throws Exception {
        // On Windows, the drive letter of the directory cannot be part of a nested path.
        Path nested = Files.createDirectories(directory.resolve("d-")
                .resolve(directory.getRoot().relativize(directory))).resolve("upload.bin");
        Files.write(nested, content);
        Assertions.assertTrue(nested.toFile().setLastModified(1000000000000L) && file.setLastModified(1000000000000L));
        Assembly assembly = newAssembly();
        assembly.addFile(file, "a-" + directory + "/d");
        assembly.addFile(nested.toFile(), "a");
        assembly.addFile(file, "b");
        assembly.addFile(new ByteArrayInputStream(content), "b-" + file);
        assembly.processTusFiles(server.getUrl() + "/assemblies/1", server.getUrl() + "/files");

        Set<String> fingerprints = new HashSet<String>();
        for (TusUpload upload : assembly.uploads) {
            Assertions.assertTrue(fingerprints.add(upload.getFingerprint()), upload.getFingerprint());
            upload.getInputStream().close();
        }
        Assertions.assertEquals(4, fingerprints.size());
    }

    /**
     * An upload can be resumed if it was paused after its last byte, when its address is not stored any more.
     * @throws Exception if the test fails
     */
    @Test
    public void resumeAfterLastByte() throws Exception {
        AtomicBoolean paused = new AtomicBoolean();
        Assembly assembly = newAssembly();
        assembly.assemblyListener = listenerAt(SIZE, assembly::pauseUploads);
        Mockito.doAnswer(invocation -> {
            paused.set(true);
            return null;
        }).when(assembly.assemblyListener).onFileUploadPaused(Mockito.any());
        assembly.addFile(file, "field");
        String url = assembly.save(true).getSslUrl();
        await(paused::get);
        assembly.resumeUploads();
        awaitUploads(assembly);

        assertUpload(0, url, "field");
        Assertions.assertTrue(addresses.isEmpty(), addresses.toString());
    }

    private interface Action {
        void run() throws Exception;
    }

    private static AssemblyListener listenerAt(long bytes, Action action) {
        AtomicBoolean done = new AtomicBoolean();
        AssemblyListener listener = Mockito.mock(AssemblyListener.class);
        Mockito.doAnswer(invocation -> {
            if (invocation.<Long>getArgument(0) >= bytes && done.compareAndSet(false, true)) {
                action.run();
            }
            return null;
        }).when(listener).onFileUploadProgress(Mockito.anyLong(), Mockito.anyLong());
        return listener;
    }

    private Assembly newAssembly() {
        Assembly assembly = new Assembly(new Transloadit("KEY", "SECRET", server.getUrl()));
        assembly.setUploadChunkSize(1000);
        assembly.setTusURLStore(store);
        return assembly;
    }

    private void assertUpload(int index, String assemblyUrl, String field) {
        Assertions.assertEquals(assemblyUrl, server.uploads.get(index).getMetadata("assembly_url"));
        Assertions.assertEquals(field, server.uploads.get(index).getMetadata("fieldname"));
        Assertions.assertArrayEquals(content, server.uploads.get(index).getBytes());
    }

    private static void awaitUploads(Assembly assembly) throws InterruptedException {
        await(assembly.threadList::isEmpty);
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long end = System.currentTimeMillis() + 10000;
        while (!condition.getAsBoolean()) {
            Assertions.assertTrue(System.currentTimeMillis() < end, "timed out");
            Thread.sleep(10);
        }
    }
}
