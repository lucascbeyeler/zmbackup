package io.zmbackup.app.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class BackupConfigTest {

    private static final EmailNotifyConfig EMAIL_NOTIFY =
            new EmailNotifyConfig(
                    EmailNotifyLevel.ALL,
                    "admin@example.com",
                    "root@example.com",
                    EmailNotifyConfig.DEFAULT_SMTP_HOST,
                    EmailNotifyConfig.DEFAULT_SMTP_PORT);

    @Test
    void rejectsMaxParallelProcessesBelowOne() {
        IllegalArgumentException exception = assertThrows(
                IllegalArgumentException.class,
                () -> new BackupConfig(
                        Path.of("/opt/zimbra/backup"),
                        Path.of("/opt/zimbra/backup"),
                        Path.of("/opt/zimbra/log/zmbackup.log"),
                        Path.of("/etc/zmbackup/blockedlist.conf"),
                        0,
                        30,
                        0,
                        true,
                        false,
                        EMAIL_NOTIFY));

        assertEquals("maxParallelProcesses must be at least 1", exception.getMessage());
    }

    @Test
    void rejectsMaxParallelProcessesAboveCeiling() {
        IllegalArgumentException exception = assertThrows(
                IllegalArgumentException.class,
                () -> new BackupConfig(
                        Path.of("/opt/zimbra/backup"),
                        Path.of("/opt/zimbra/backup"),
                        Path.of("/opt/zimbra/log/zmbackup.log"),
                        Path.of("/etc/zmbackup/blockedlist.conf"),
                        257,
                        30,
                        0,
                        true,
                        false,
                        EMAIL_NOTIFY));

        assertEquals("maxParallelProcesses must be at most 256", exception.getMessage());
    }

    @Test
    void acceptsMaxParallelProcessesAtTheCeiling() {
        BackupConfig config = new BackupConfig(
                Path.of("/opt/zimbra/backup"),
                Path.of("/opt/zimbra/backup"),
                Path.of("/opt/zimbra/log/zmbackup.log"),
                Path.of("/etc/zmbackup/blockedlist.conf"),
                256,
                30,
                0,
                true,
                false,
                EMAIL_NOTIFY);

        assertEquals(256, config.maxParallelProcesses());
    }

    @Test
    void rejectsNegativeRotateDays() {
        IllegalArgumentException exception = assertThrows(
                IllegalArgumentException.class,
                () -> new BackupConfig(
                        Path.of("/opt/zimbra/backup"),
                        Path.of("/opt/zimbra/backup"),
                        Path.of("/opt/zimbra/log/zmbackup.log"),
                        Path.of("/etc/zmbackup/blockedlist.conf"),
                        3,
                        -1,
                        0,
                        true,
                        false,
                        EMAIL_NOTIFY));

        assertEquals("rotateDays must not be negative", exception.getMessage());
    }

    @Test
    void rejectsMinFreeSpacePercentOutsideZeroToOneHundred() {
        for (int percent : new int[] {-1, 101}) {
            IllegalArgumentException exception =
                    assertThrows(IllegalArgumentException.class, () -> withMinFreeSpacePercent(percent));

            assertEquals("minFreeSpacePercent must be between 0 and 100", exception.getMessage());
        }
    }

    @Test
    void acceptsMinFreeSpacePercentAtItsLimits() {
        assertEquals(0, withMinFreeSpacePercent(0).minFreeSpacePercent());
        assertEquals(100, withMinFreeSpacePercent(100).minFreeSpacePercent());
    }

    private static BackupConfig withMinFreeSpacePercent(int minFreeSpacePercent) {
        return new BackupConfig(
                Path.of("/opt/zimbra/backup"),
                Path.of("/opt/zimbra/backup"),
                Path.of("/opt/zimbra/log/zmbackup.log"),
                Path.of("/etc/zmbackup/blockedlist.conf"),
                3,
                30,
                minFreeSpacePercent,
                true,
                false,
                EMAIL_NOTIFY);
    }

    @Test
    void rejectsNullWorkDir() {
        assertThrows(
                NullPointerException.class,
                () -> new BackupConfig(
                        null,
                        Path.of("/opt/zimbra/backup"),
                        Path.of("/opt/zimbra/log/zmbackup.log"),
                        Path.of("/etc/zmbackup/blockedlist.conf"),
                        3,
                        30,
                        0,
                        true,
                        false,
                        EMAIL_NOTIFY));
    }

    @Test
    void rejectsNullMetadataDir() {
        assertThrows(
                NullPointerException.class,
                () -> new BackupConfig(
                        Path.of("/opt/zimbra/backup"),
                        null,
                        Path.of("/opt/zimbra/log/zmbackup.log"),
                        Path.of("/etc/zmbackup/blockedlist.conf"),
                        3,
                        30,
                        0,
                        true,
                        false,
                        EMAIL_NOTIFY));
    }

    @Test
    void rejectsNullLogFile() {
        assertThrows(
                NullPointerException.class,
                () -> new BackupConfig(
                        Path.of("/opt/zimbra/backup"),
                        Path.of("/opt/zimbra/backup"),
                        null,
                        Path.of("/etc/zmbackup/blockedlist.conf"),
                        3,
                        30,
                        0,
                        true,
                        false,
                        EMAIL_NOTIFY));
    }

    @Test
    void rejectsNullBlockedListFile() {
        assertThrows(
                NullPointerException.class,
                () -> new BackupConfig(
                        Path.of("/opt/zimbra/backup"), Path.of("/opt/zimbra/backup"),
                        Path.of("/opt/zimbra/log/zmbackup.log"), null, 3, 30, 0, true, false,
                        EMAIL_NOTIFY));
    }

    @Test
    void rejectsNullEmailNotify() {
        assertThrows(
                NullPointerException.class,
                () -> new BackupConfig(
                        Path.of("/opt/zimbra/backup"),
                        Path.of("/opt/zimbra/backup"),
                        Path.of("/opt/zimbra/log/zmbackup.log"),
                        Path.of("/etc/zmbackup/blockedlist.conf"),
                        3,
                        30,
                        0,
                        true,
                        false,
                        null));
    }

    @Test
    void acceptsZeroRotateDaysAndOneMaxParallelProcess() {
        BackupConfig config = new BackupConfig(
                Path.of("/opt/zimbra/backup"),
                Path.of("/opt/zimbra/backup"),
                Path.of("/opt/zimbra/log/zmbackup.log"),
                Path.of("/etc/zmbackup/blockedlist.conf"),
                1,
                0,
                0,
                true,
                false,
                EMAIL_NOTIFY);

        assertEquals(1, config.maxParallelProcesses());
        assertEquals(0, config.rotateDays());
    }

    @Test
    void acceptsMetadataDirDifferentFromWorkDir() {
        BackupConfig config = new BackupConfig(
                Path.of("/mnt/nas/zmbackup"),
                Path.of("/var/zmbackup"),
                Path.of("/opt/zimbra/log/zmbackup.log"),
                Path.of("/etc/zmbackup/blockedlist.conf"),
                3,
                30,
                0,
                true,
                false,
                EMAIL_NOTIFY);

        assertEquals(Path.of("/mnt/nas/zmbackup"), config.workDir());
        assertEquals(Path.of("/var/zmbackup"), config.metadataDir());
    }
}
