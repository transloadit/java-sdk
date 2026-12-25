package com.transloadit.sdk;

import io.tus.java.client.TusUpload;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;

/**
 * A {@link TusUpload} which remembers its file, so that the file can be opened again for another attempt.
 */
class TusFileUpload extends TusUpload {
    private final File file;

    TusFileUpload(File file) throws FileNotFoundException {
        super(file);
        this.file = file;
    }

    /**
     * Closes the current input stream and opens the file again.
     * @throws IOException if the file cannot be opened
     */
    void reopen() throws IOException {
        getInputStream().close();
        setInputStream(new FileInputStream(file));
    }
}
