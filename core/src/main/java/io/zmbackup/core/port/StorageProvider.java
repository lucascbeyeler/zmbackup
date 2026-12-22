package io.zmbackup.core.port;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Where backup files are kept. Implementations must not trust sessionId or account: not every value is
 * checked before it gets here.
 */
public interface StorageProvider {

    OutputStream openWrite(String sessionId, String account, String suffix) throws IOException;

    InputStream openRead(String sessionId, String account, String suffix) throws IOException;

    /**
     * Returns false only when the file is certainly missing. Any other problem must throw, or a restore could
     * skip an account and still report success.
     */
    boolean exists(String sessionId, String account, String suffix) throws IOException;

    /** Like exists, returns false only when nothing is certainly there. */
    boolean sessionExists(String sessionId) throws IOException;

    long sizeOfAccount(String sessionId, String account) throws IOException;

    long sizeOfSession(String sessionId) throws IOException;

    void deleteSession(String sessionId) throws IOException;

    int deleteEmptyFiles() throws IOException;
}
