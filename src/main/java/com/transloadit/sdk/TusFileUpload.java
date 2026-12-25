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
    private final long lastModified;

    TusFileUpload(File file) throws FileNotFoundException {
        super(file);
        this.file = file;
        this.lastModified = file.lastModified();
    }

    /**
     * Closes the current input stream and opens the file again.
     * @return false if the file is not the same any more as when it was opened first
     * @throws IOException if the file cannot be opened
     */
    boolean reopen() throws IOException {
        getInputStream().close();
        setInputStream(new FileInputStream(file));
        return file.length() == getSize() && file.lastModified() == lastModified;
    }
}
