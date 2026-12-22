package io.zmbackup.app.cli;

import io.zmbackup.app.AppContext;
import io.zmbackup.app.config.AppConfig;
import io.zmbackup.app.config.YamlConfigLoader;
import io.zmbackup.core.port.LockContentionException;
import io.zmbackup.core.port.RunLock;
import java.io.PrintWriter;
import java.nio.file.Path;
import java.util.List;

/**
 * Takes the run lock before building the AppContext, which opens the database. The other way round, a second
 * command could hit a busy database and show a confusing SQLite error.
 */
final class LockedExecution {

    /** Its own code, so scripts can tell "already running" from a real failure. */
    static final int LOCK_CONTENTION_EXIT_CODE = 4;

    private LockedExecution() {}

    static Integer run(Path configFile, PrintWriter err, ContextBody body) throws Exception {
        return run(configFile, err, AppContext.ALL_LOCK_RESOURCES, body);
    }

    static Integer run(Path configFile, PrintWriter err, List<String> lockResources, ContextBody body)
            throws Exception {
        AppConfig config = YamlConfigLoader.load(configFile);
        try (RunLock lock = AppContext.acquireRunLock(config, lockResources)) {
            return body.call(new AppContext(config));
        } catch (LockContentionException e) {
            err.println(e.getMessage());
            return LOCK_CONTENTION_EXIT_CODE;
        }
    }

    interface ContextBody {
        Integer call(AppContext context) throws Exception;
    }
}
