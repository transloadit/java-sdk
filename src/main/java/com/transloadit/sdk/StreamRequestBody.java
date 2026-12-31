package com.transloadit.sdk;

import okhttp3.MediaType;
import okhttp3.RequestBody;
import okio.BufferedSink;

import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;

/**
 * Sends an input stream to its end, without keeping it in memory. The length is not known before.
 */
class StreamRequestBody extends RequestBody {
    private static final int BUFFER_SIZE = 8192;
    private final InputStream stream;
    private volatile boolean hasBeenRead = false;
    private volatile IOException readError;

    StreamRequestBody(InputStream stream) {
        this.stream = Objects.requireNonNull(stream, "The input stream must not be null.");
    }

    /**
     * Tells whether reading has started, so that the stream can't be sent from its start any more.
     * @return true / false
     */
    boolean hasBeenRead() {
        return hasBeenRead;
    }

    /**
     * Returns the error of the stream itself, as opposed to errors of the connection.
     * @return the error or null
     */
    IOException getReadError() {
        return readError;
    }

    @Override
    public MediaType contentType() {
        return MediaType.parse("application/octet-stream");
    }

    @Override
    public boolean isOneShot() {
        return true;
    }

    @Override
    public void writeTo(BufferedSink sink) throws IOException {
        hasBeenRead = true;
        byte[] buffer = new byte[BUFFER_SIZE];
        int length = read(buffer);
        while (length != -1) {
            sink.write(buffer, 0, length);
            length = read(buffer);
        }
    }

    private int read(byte[] buffer) throws IOException {
        try {
            return stream.read(buffer);
        } catch (IOException e) {
            readError = e;
            throw e;
        }
    }
}
