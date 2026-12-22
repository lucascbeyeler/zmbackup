package io.zmbackup.core.port;

import java.io.IOException;

/**
 * Stops two commands from working on the same install at once. Taking a lock that is held throws
 * LockContentionException.
 */
public interface RunLock extends AutoCloseable {

    @Override
    void close() throws IOException;
}
