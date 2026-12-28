package com.transloadit.sdk;

import io.tus.java.client.TusUpload;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;

/**
 * A {@link TusUpload} which remembers its file, so that the file can be read again for another attempt.
 */
class TusFileUpload extends TusUpload {
    private final File file;
    private final long lastModified;
    private final FileInputStream fileStream;

    TusFileUpload(File file) throws FileNotFoundException {
        super(file);
        this.file = file;
        this.lastModified = file.lastModified();
        this.fileStream = (FileInputStream) getInputStream();
    }

    /**
     * Tells whether the file can be read again.
     * @return false if the input stream was replaced, for example by one which changes the content of the file
     */
    boolean canRewind() {
        return getInputStream() == fileStream;
    }

    /**
     * Goes back to the start of the file. It stays open, so a file which replaced it at its path is never read.
     * @return false if the file is not the same any more as when it was opened
     * @throws IOException if the file cannot be read
     */
    boolean rewind() throws IOException {
        fileStream.getChannel().position(0);
        // This also makes the upload forget its position in the stream.
        setInputStream(fileStream);
        return file.length() == getSize() && file.lastModified() == lastModified;
    }
}
