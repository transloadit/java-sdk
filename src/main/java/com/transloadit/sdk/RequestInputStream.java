package com.transloadit.sdk;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * An input stream which knows whether the current upload request has read from it.
 * The tus client marks the position in the stream whenever it starts a request, and it only starts one at an offset
 * which was confirmed by the server.
 */
class RequestInputStream extends FilterInputStream {
    private boolean hasBeenRead = false;

    /**
     * Wraps an input stream. It is buffered here if it does not support marks, as the tus client would otherwise
     * add its own buffer and hide what is read from there.
     * @param input the input stream
     */
    RequestInputStream(InputStream input) {
        super(input.markSupported() ? input : new BufferedInputStream(input));
    }

    /**
     * Tells whether something may have been read since the current request was started.
     * @return false only if nothing was read for sure
     */
    boolean hasBeenRead() {
        return hasBeenRead;
    }

    @Override
    public synchronized void mark(int readLimit) {
        super.mark(readLimit);
        hasBeenRead = false;
    }

    @Override
    public int read() throws IOException {
        // Set before reading, because a failed read may have consumed something as well.
        hasBeenRead = true;
        return super.read();
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        hasBeenRead = true;
        return super.read(buffer, offset, length);
    }

    /**
     * Skips exactly the given number of bytes, because the tus client does not check how many were skipped.
     * @param count number of bytes
     * @return the same number, or 0 if it is negative
     * @throws IOException if the stream ends before
     */
    @Override
    public long skip(long count) throws IOException {
        long remaining = Math.max(count, 0);
        while (remaining > 0) {
            long skipped = super.skip(remaining);
            if (skipped <= 0) {
                // Only reading tells whether the stream has ended.
                if (in.read() == -1) {
                    throw new EOFException("The input stream ends " + remaining + " bytes before the upload offset");
                }
                skipped = 1;
            }
            remaining -= skipped;
        }
        return Math.max(count, 0);
    }
}
