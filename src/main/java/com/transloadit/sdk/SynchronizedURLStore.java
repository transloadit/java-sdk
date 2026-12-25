package com.transloadit.sdk;

import io.tus.java.client.TusURLMemoryStore;

import java.net.URL;

/**
 * A {@link TusURLMemoryStore} which can be used by several upload threads.
 */
class SynchronizedURLStore extends TusURLMemoryStore {
    @Override
    public synchronized void set(String fingerprint, URL url) {
        super.set(fingerprint, url);
    }

    @Override
    public synchronized URL get(String fingerprint) {
        return super.get(fingerprint);
    }

    @Override
    public synchronized void remove(String fingerprint) {
        super.remove(fingerprint);
    }
}
