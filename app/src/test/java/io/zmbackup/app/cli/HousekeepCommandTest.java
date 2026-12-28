package io.zmbackup.app.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.zmbackup.app.AppContext;
import io.zmbackup.app.PidLock;
import io.zmbackup.core.domain.BackupAccountRecord;
import io.zmbackup.core.domain.BackupSession;
import io.zmbackup.core.domain.BackupType;
import io.zmbackup.core.domain.SessionStatus;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

class HousekeepCommandTest {

    @TempDir
    Path tempDir;

    @Test
    void removesOldSessionsAndEmptyFiles() throws Exception {
        Path configFile = writeConfig(7);
        AppContext context = AppContext.fromConfigFile(configFile);
        Instant now = Instant.now();

        BackupSession old = session("ldap-old", now.minus(10, ChronoUnit.DAYS));
        context.metadataStore().save(old);
        context.metadataStore()
                .recordAccountBackup(
                        new BackupAccountRecord(null, "ldap-old", "alice@example.com", 1024L, now, now));
        try (var writer = context.storageProvider().openWrite("ldap-old", "alice@example.com", "ldiff")) {
            writer.write("dn: uid=alice\n".getBytes());
        }

        BackupSession recent = session("ldap-recent", now.minus(1, ChronoUnit.DAYS));
        context.metadataStore().save(recent);
        context.metadataStore()
                .recordAccountBackup(
                        new BackupAccountRecord(null, "ldap-recent", "bob@example.com", 1024L, now, now));
        context.storageProvider().openWrite("ldap-recent", "bob@example.com", "ldiff").close();
        context.storageProvider().openWrite("ldap-recent", "carol@example.com", "ldiff").close();
        try (var writer = context.storageProvider().openWrite("ldap-recent", "dan@example.com", "ldiff")) {
            writer.write("dn: uid=dan\n".getBytes());
        }

        StringWriter out = new StringWriter();
        CommandLine cmd = commandLine(out);

        int exitCode = cmd.execute("--config", configFile.toString(), "housekeep");

        assertEquals(0, exitCode);
        String output = out.toString();
        assertTrue(output.contains("Backup session ldap-old removed."));
        assertTrue(output.contains("empty file(s) removed."));
        assertFalse(output.contains("ldap-recent removed"));
        assertTrue(context.metadataStore().findSession("ldap-old").isEmpty());
        assertTrue(context.metadataStore().findSession("ldap-recent").isPresent());
        assertTrue(context.storageProvider().exists("ldap-recent", "dan@example.com", "ldiff"));
        assertFalse(context.storageProvider().exists("ldap-recent", "bob@example.com", "ldiff"));
        assertFalse(context.storageProvider().exists("ldap-recent", "carol@example.com", "ldiff"));
    }

    @Test
    void keepsAnExpiredFullWhileItsLastIncrementalIsUnexpiredWhenChainPreservationIsEnabled() throws Exception {
        Path configFile = writeConfig(7, true);
        AppContext context = AppContext.fromConfigFile(configFile);
        Instant now = Instant.now();

        BackupSession full = new BackupSession(
                "full-old",
                BackupType.FULL,
                SessionStatus.FINISHED,
                now.minus(10, ChronoUnit.DAYS),
                now.minus(10, ChronoUnit.DAYS),
                1024L);
        BackupSession inc = new BackupSession(
                "inc-recent",
                BackupType.INCREMENTAL,
                SessionStatus.FINISHED,
                now.minus(1, ChronoUnit.DAYS),
                now.minus(1, ChronoUnit.DAYS),
                1024L);
        context.metadataStore().save(full);
        context.metadataStore().save(inc);
        for (String sessionId : new String[] {"full-old", "inc-recent"}) {
            try (var writer = context.storageProvider().openWrite(sessionId, "alice@example.com", "tgz")) {
                writer.write(new byte[] {1});
            }
        }

        StringWriter out = new StringWriter();
        int exitCode = commandLine(out).execute("--config", configFile.toString(), "housekeep");

        assertEquals(0, exitCode);
        assertFalse(out.toString().contains("Backup session full-old removed."));
        assertTrue(context.metadataStore().findSession("full-old").isPresent());
        assertTrue(context.storageProvider().exists("full-old", "alice@example.com", "tgz"));
    }

    @Test
    void warnsAboutASessionWithNoBackupContentInStorage() throws Exception {
        Path configFile = writeConfig(30);
        AppContext context = AppContext.fromConfigFile(configFile);
        Instant now = Instant.now();

        BackupSession ghost = session("ldap-ghost", now);
        context.metadataStore().save(ghost);
        context.metadataStore()
                .recordAccountBackup(
                        new BackupAccountRecord(null, "ldap-ghost", "alice@example.com", 1024L, now, now));

        StringWriter out = new StringWriter();
        CommandLine cmd = commandLine(out);

        int exitCode = cmd.execute("--config", configFile.toString(), "housekeep");

        assertEquals(0, exitCode);
        assertTrue(out.toString()
                .contains("Warning: session ldap-ghost has no backup content in storage"));
        assertTrue(out.toString().contains("zmbackup delete --session ldap-ghost"));
        assertTrue(context.metadataStore().findSession("ldap-ghost").isPresent());
    }

    @Test
    void removesUnexpiredBackupsToFreeSpaceButKeepsTheNewestAndWarns() throws Exception {
        Path configFile = writeConfig(30);
        // A disk in use never has this much free, so everything that may be removed is.
        Files.writeString(
                configFile,
                Files.readString(configFile)
                        .replace("  rotateDays: 30\n", "  rotateDays: 30\n  minFreeSpacePercent: 100\n"));
        AppContext context = AppContext.fromConfigFile(configFile);
        Instant now = Instant.now();
        for (int day = 1; day <= 2; day++) {
            String sessionId = "ldap-" + day;
            context.metadataStore().save(session(sessionId, now.minus(10 - day, ChronoUnit.DAYS)));
            context.metadataStore()
                    .recordAccountBackup(
                            new BackupAccountRecord(null, sessionId, "alice@example.com", 1L, now, now));
            try (var writer = context.storageProvider().openWrite(sessionId, "alice@example.com", "ldiff")) {
                writer.write(1);
            }
        }

        StringWriter out = new StringWriter();
        int exitCode = commandLine(out).execute("--config", configFile.toString(), "housekeep");

        assertEquals(0, exitCode);
        assertTrue(out.toString().contains("Backup session ldap-1 removed to free space."));
        assertTrue(out.toString().contains("Warning: Only "));
        assertFalse(context.storageProvider().sessionExists("ldap-1"));
        assertTrue(context.storageProvider().sessionExists("ldap-2"));
        assertTrue(context.metadataStore().findSession("ldap-2").isPresent());
        assertTrue(Files.readString(tempDir.resolve("zmbackup.log")).contains("ldap-1 removed to free space"));
    }

    @Test
    void failsWithoutRunningWhenAnotherProcessHoldsTheLock() throws Exception {
        Path configFile = writeConfig(7);
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        CommandLine cmd = Main.commandLine();
        cmd.setOut(new PrintWriter(out));
        cmd.setErr(new PrintWriter(err));

        try (PidLock lock = PidLock.acquire(tempDir, "full")) {
            int exitCode = cmd.execute("--config", configFile.toString(), "housekeep");

            assertEquals(LockedExecution.LOCK_CONTENTION_EXIT_CODE, exitCode);
            assertTrue(err.toString().contains("already running"));
        }
    }

    private static BackupSession session(String sessionId, Instant completedAt) {
        return new BackupSession(
                sessionId, BackupType.LDAP, SessionStatus.FINISHED, completedAt.minusSeconds(60), completedAt, 1024L);
    }

    private Path writeConfig(int rotateDays) throws IOException {
        return writeConfig(rotateDays, false);
    }

    private Path writeConfig(int rotateDays, boolean preserveIncrementalChains) throws IOException {
        Path configFile = tempDir.resolve("zmbackup.yaml");
        Files.writeString(
                configFile,
                """
                zimbraLdap:
                  url: ldap://127.0.0.1:389
                  bindDn: uid=zimbra,cn=admins,cn=zimbra
                  bindPassword: secret
                  sslEnabled: false
                zimbraMailbox:
                  backupUser: %s
                  restBaseUrl: https://127.0.0.1:7071
                  adminUser: zimbra
                  adminPassword: secret
                backup:
                  workDir: %s
                  logFile: %s
                  blockedListFile: %s
                  rotateDays: %d
                  preserveIncrementalChains: %b
                  emailNotify:
                    recipient: admin@example.com
                    sender: root@example.com
                allowInsecure: true
                """
                        .formatted(
                                System.getProperty("user.name"),
                                tempDir,
                                tempDir.resolve("zmbackup.log"),
                                tempDir.resolve("blockedlist.conf"),
                                rotateDays,
                                preserveIncrementalChains));
        return configFile;
    }

    private static CommandLine commandLine(StringWriter out) {
        CommandLine cmd = Main.commandLine();
        cmd.setOut(new PrintWriter(out));
        cmd.setErr(new PrintWriter(new StringWriter()));
        return cmd;
    }
}
