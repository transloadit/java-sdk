package com.transloadit.sdk;

import com.transloadit.sdk.exceptions.LocalOperationException;
import io.tus.java.client.ProtocolException;
import io.tus.java.client.TusClient;
import io.tus.java.client.TusExecutor;
import io.tus.java.client.TusUpload;
import io.tus.java.client.TusUploader;

import java.io.IOException;
import java.io.InputStream;


/**
 * This class provides a TusUpload as Thread in order to enable parallel Uploads.
 */
class TusUploadRunnable implements Runnable {
    protected TusUploader tusUploader;
    protected TusUpload tusUpload;
    protected TusClient tusClient;
    protected TusExecutor tusExecutor;
    protected Assembly assembly;

    protected int uploadChunkSize;
    protected String name;

    // Guarded by the lock. Everything else is only used by the upload thread.
    private boolean isPaused = false;
    // The uploader cannot be used any more, because it was finished for a pause or because it failed.
    volatile boolean mustReopen = false;
    // Without anything sent, the uploader is still at the offset it was opened with.
    private boolean hasSentChunk = false;
    // The listener was told about a pause, but not yet that the upload goes on.
    private boolean mustReportResume = false;
    // All uploads were aborted, which is already reported to the listener.
    private volatile boolean isAborted = false;
    // The server has confirmed the whole upload, so nothing is left to be sent.
    private boolean isComplete = false;
    // Notices reads from an input which cannot be read again. It is null for files.
    private RequestInputStream requestInput;
    // The same input without that wrapper.
    private InputStream originalInput;
    // Offset up to which the upload has been counted as progress.
    private long countedOffset = 0;
    protected final Object lock;


    /**
     * Constructs an new Instance of the TusUploadThread.
     * @param tusClient Instance of the current {@link TusClient}.
     * @param tusUpload The {@link TusUpload} to be uploaded.
     * @param assembly The calling Assembly instance
     * @param uploadChunkSize The size of an uploadable chunk
     */
   TusUploadRunnable(TusClient tusClient, TusUpload tusUpload, int uploadChunkSize, Assembly assembly) {
        this.tusClient = tusClient;
        this.tusUpload = tusUpload;
        this.assembly = assembly;
        this.uploadChunkSize = uploadChunkSize;
        this.tusExecutor = getTusExecutor();
        this.lock = new Object();

        this.name = "Upload - " + tusUpload.getMetadata().get("filename");
    }

    /**
     * The method to be started by the Task Executor.
     */
    public void run() {
        try {
            if (isAborted) {
                // Aborted while it was waiting for another upload.
                return;
            }
            if (!canRewind()) {
                originalInput = tusUpload.getInputStream();
                requestInput = new RequestInputStream(originalInput);
                tusUpload.setInputStream(requestInput);
            }
            TusUploader uploader;
            try {
                uploader = tusClient.resumeOrCreateUpload(tusUpload);
            } catch (NumberFormatException e) {
                throw new IOException(name + " got an invalid offset from the server", e);
            }
            try {
                useUploader(uploader);
                tusExecutor.makeAttempts();
            } finally {
                // No attempt follows, so the input is not needed any more.
                closeInput();
                assembly.removeStreamAddress(tusUpload);
            }
        } catch (ProtocolException | IOException e) {
            if (!isAborted) {
                assembly.threadThrowsRequestException(this.name, e);
            }
        } finally {
            closeFile();
            assembly.removeThreadFromList(this);
        }
    }

    private boolean canRewind() {
        return tusUpload instanceof TusFileUpload && ((TusFileUpload) tusUpload).canRewind();
    }

    /**
     * Closes the file, if this upload has opened one. Input streams given by the customer are left alone, as long as
     * their upload has not been started.
     */
    void closeFile() {
        if (assembly.removeFileUpload(tusUpload) || tusUpload instanceof TusFileUpload) {
            closeInput();
        }
    }

    private void closeInput() {
        try {
            tusUpload.getInputStream().close();
        } catch (IOException e) {
            // The input has only been read, so nothing is lost.
        }
    }

    /**
     * Tells this upload that all uploads were aborted, so that it ends and does not report anything any more.
     */
    void setAborted() {
        synchronized (lock) {
            isAborted = true;
            lock.notifyAll();
        }
    }

    private void countProgress(long bytes) {
        countedOffset += bytes;
        if (!isAborted) {
            assembly.updateUploadProgress(bytes);
        }
    }

    /**
     * Continues with a new uploader and corrects the progress to the offset known by the server.
     * @param uploader the new uploader
     */
    private void useUploader(TusUploader uploader) {
        if (uploadChunkSize > 0) {
            uploader.setChunkSize(uploadChunkSize);
        }
        tusUploader = uploader;
        hasSentChunk = false;
        mustReopen = false;
        // The offset of an empty file does not tell anything, so its request is always sent.
        isComplete = uploader.getOffset() > 0 && uploader.getOffset() == tusUpload.getSize();
        long correction = uploader.getOffset() - countedOffset;
        if (correction != 0) {
            countProgress(correction);
        }
    }

    /**
     * Opens a new uploader for the same upload at the offset known by the server.
     * @throws ProtocolException if the server rejects the request
     * @throws IOException if the request fails or the upload cannot be continued at that offset
     */
    private void reopen() throws ProtocolException, IOException {
        if (canRewind() && !((TusFileUpload) tusUpload).rewind()) {
            tusExecutor.setDelays(new int[0]);
            throw new IOException(name + " cannot be continued, because its file was changed meanwhile");
        }
        TusUploader uploader;
        try {
            uploader = tusClient.beginOrResumeUploadFromURL(tusUpload, tusUploader.getUploadURL());
        } catch (NumberFormatException e) {
            throw new IOException(name + " got an invalid offset from the server", e);
        }
        // An input stream is exactly at the end of what was confirmed before, and cannot go anywhere else.
        if (!canRewind() && uploader.getOffset() != tusUploader.getOffset()) {
            tusExecutor.setDelays(new int[0]);
            throw new IOException(name + " cannot be continued, because the server is at offset "
                    + uploader.getOffset() + " instead of " + tusUploader.getOffset()
                    + " and its input stream cannot be read again");
        }
        useUploader(uploader);
    }

    /**
     * Returns a {@link TusExecutor} instance, which handles upload coordination.
     * This Executor also handles pause States if it's calling thread is paused.
     * @return {@link TusExecutor}
     */
    private TusExecutor getTusExecutor() {
        return new TusExecutor() {
            @Override
            protected void makeAttempt() throws ProtocolException, IOException {
                try {
                    uploadChunks();
                } catch (ProtocolException | IOException e) {
                    boolean isRetryable = !(e instanceof ProtocolException) || ((ProtocolException) e).shouldRetry();
                    // Requests which fail before they read from an input stream can be retried.
                    if (isRetryable && !mustReopen && !canRewind() && requestInput.hasBeenRead()) {
                        setDelays(new int[0]);
                        throw new IOException(name + " was interrupted and not retried, because its input stream "
                                + "cannot be read again. Reason: " + e.getMessage(), e);
                    }
                    mustReopen = true;
                    throw e;
                }
            }
        };
    }

    /**
     * Uploads until the end of the file or stream, or until the thread is interrupted.
     * @throws ProtocolException if the server rejects a request
     * @throws IOException if the file cannot be read or a request fails
     */
    private void uploadChunks() throws ProtocolException, IOException {
        int uploadedChunk = 0;
        try {
            while (uploadedChunk > -1) {
                throwIfAborted();
                waitWhilePaused();
                throwIfAborted();
                if (mustReopen || mustReportResume || isComplete) {
                    if (mustReopen && !isComplete) {
                        reopen();
                        throwIfAborted();
                    }
                    // The declared size of a stream is only an estimate.
                    if (isComplete && requestInput != null && requestInput.read() != -1) {
                        tusExecutor.setDelays(new int[0]);
                        mustReopen = true;
                        throw new IOException(name + " is incomplete, because its input has more than "
                                + tusUpload.getSize() + " bytes");
                    }
                    if (mustReportResume) {
                        mustReportResume = false;
                        assembly.getRunnableAssemblyListener().onFileUploadResumed(name);
                        throwIfAborted();
                    }
                    if (isComplete) {
                        assembly.uploadCompleted(tusUpload);
                        return;
                    }
                    // The upload may have been paused again meanwhile.
                    continue;
                }
                if (originalInput != null) {
                    assembly.markAsRead(originalInput);
                }
                hasSentChunk = true;
                uploadedChunk = tusUploader.uploadChunk();
                if (uploadedChunk > -1) {
                    countProgress(uploadedChunk);
                }
            }
            tusUploader.finish();
            if (tusUploader.getOffset() != tusUpload.getSize()) {
                tusExecutor.setDelays(new int[0]);
                mustReopen = true;
                throw new IOException(name + " is incomplete, because its input had " + tusUploader.getOffset()
                        + " instead of " + tusUpload.getSize() + " bytes");
            }
            assembly.uploadCompleted(tusUpload);
        } catch (InterruptedException e) {
            if (!isAborted) {
                assembly.threadThrowsLocalOperationException(name, e);
            }
        } finally {
            if (uploadedChunk > -1 && !mustReopen) {
                try {
                    // The input stays open for the next attempt.
                    tusUploader.finish(false);
                } catch (ProtocolException | IOException e) {
                    // The upload has failed or was aborted before, and only that is reported.
                }
            }
        }
    }

    private void throwIfAborted() throws InterruptedException {
        // A callback may have cleared the interrupt flag.
        if (isAborted || Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("INTERRUPTED");
        }
    }

    /**
     * Finishes the current request and waits, if the upload is paused.
     * @throws ProtocolException if the server rejects the current request
     * @throws IOException if the current request fails
     * @throws InterruptedException if the upload is aborted
     */
    private void waitWhilePaused() throws ProtocolException, IOException, InterruptedException {
        synchronized (lock) {
            if (!isPaused) {
                return;
            }
        }
        // A new uploader is always opened for a file, which also checks that the file is unchanged.
        if ((hasSentChunk || canRewind()) && !mustReopen) {
            tusUploader.finish(false);
            mustReopen = true;
            isComplete |= hasSentChunk && tusUploader.getOffset() == tusUpload.getSize();
        }
        // Without a report that the upload goes on, it is still paused for the listener.
        if (!mustReportResume) {
            mustReportResume = true;
            // The listener is called without the lock, as it may wait for a thread which pauses or resumes.
            assembly.getRunnableAssemblyListener().onFileUploadPaused(name);
        }
        synchronized (lock) {
            while (isPaused && !isAborted) {
                lock.wait();
            }
        }
    }

    /**
     * Pauses the upload after the current chunk.
     * @throws LocalOperationException - If resuming has been disabled.
     */
    public void setPaused() throws LocalOperationException {
        if (!tusClient.resumingEnabled()) {
            throw new LocalOperationException("Resuming has been disabled");
        }
        synchronized (lock) {
            isPaused = true;
        }
    }

    /**
     * Resumes the upload. The upload thread sends the necessary requests, retries them and reports their errors.
     */
    public void setUnPaused() {
        synchronized (lock) {
            isPaused = false;
            lock.notifyAll();
        }
    }
}
