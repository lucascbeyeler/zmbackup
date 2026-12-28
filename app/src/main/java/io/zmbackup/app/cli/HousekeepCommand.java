package io.zmbackup.app.cli;

import io.zmbackup.core.domain.BackupSession;
import io.zmbackup.core.domain.HumanReadableSize;
import io.zmbackup.core.domain.SpaceRotationResult;
import io.zmbackup.core.service.HousekeepService;
import java.io.IOException;
import java.io.PrintWriter;
import java.util.List;
import java.util.concurrent.Callable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Spec;

@Command(name = "housekeep", description = "Prune old and empty backup sessions.")
public final class HousekeepCommand implements Callable<Integer> {

    private static final Logger LOG = LoggerFactory.getLogger(HousekeepCommand.class);

    @ParentCommand
    private Main parent;

    @Spec
    private CommandSpec spec;

    @Override
    public Integer call() throws Exception {
        PrintWriter out = spec.commandLine().getOut();

        return LockedExecution.run(parent.configFile(), spec.commandLine().getErr(), context -> {
            HousekeepService housekeepService = context.housekeepService();
            out.println("Removing old backup sessions - please wait.");
            List<BackupSession> rotated = housekeepService.rotateOldSessions(
                    context.config().backup().rotateDays(),
                    context.config().backup().preserveIncrementalChains());
            for (BackupSession session : rotated) {
                out.println("Backup session " + session.sessionId() + " removed.");
            }

            out.println("Removing empty files - please wait.");
            int emptyFilesRemoved = housekeepService.cleanEmpty();
            out.println(emptyFilesRemoved + " empty file(s) removed.");

            int minimumFreePercent = context.config().backup().minFreeSpacePercent();
            if (minimumFreePercent > 0) {
                freeSpace(housekeepService, minimumFreePercent, out);
            }

            for (BackupSession ghost : context.sessionService().findGhostSessions()) {
                out.println("Warning: session " + ghost.sessionId() + " has no backup content in storage but its "
                        + "metadata row still exists - run 'zmbackup delete --session " + ghost.sessionId()
                        + "' to remove it.");
            }

            return 0;
        });
    }

    /** Also logs, because the cron job discards the output and these backups go before rotateDays. */
    private static void freeSpace(HousekeepService housekeepService, int minimumFreePercent, PrintWriter out)
            throws IOException {
        out.println("Checking that " + minimumFreePercent + "% of the backup storage is free - please wait.");
        SpaceRotationResult result = housekeepService.freeSpace(minimumFreePercent);
        for (BackupSession session : result.removed()) {
            String message = "Backup session " + session.sessionId() + " removed to free space.";
            out.println(message);
            LOG.info(message);
        }
        if (result.freeBytes().isEmpty()) {
            out.println("The backup storage does not report its free space - nothing to do.");
        } else if (result.belowMinimum()) {
            String message = "Only " + HumanReadableSize.format(result.freeBytes().getAsLong()) + " free, less than"
                    + " the " + HumanReadableSize.format(result.minimumFreeBytes()) + " (" + minimumFreePercent
                    + "%) set in backup.minFreeSpacePercent, and no other backup can be removed safely."
                    + " The next backup may run out of space.";
            out.println("Warning: " + message);
            LOG.warn(message);
        }
    }
}
