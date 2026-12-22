package io.zmbackup.core.port;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;

public interface ServerConfigArchiver {

    void export(OutputStream destination) throws IOException;

    /** Returns the files that could not be written. They are skipped, not treated as a failure. */
    List<String> restore(InputStream source) throws IOException;
}
