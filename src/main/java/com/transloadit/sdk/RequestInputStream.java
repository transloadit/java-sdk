package com.transloadit.sdk;

import java.io.BufferedInputStream;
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
}
