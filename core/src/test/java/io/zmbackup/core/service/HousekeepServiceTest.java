package io.zmbackup.core.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.zmbackup.core.domain.BackupAccountRecord;
import io.zmbackup.core.domain.BackupSession;
import io.zmbackup.core.domain.BackupType;
import io.zmbackup.core.domain.SessionStatus;
import io.zmbackup.core.domain.SpaceRotationResult;
import io.zmbackup.core.port.MetadataStore;
import io.zmbackup.core.port.StorageProvider;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

class HousekeepServiceTest {

    private final InMemoryStorageProvider storageProvider = new InMemoryStorageProvider();
    private final InMemoryMetadataStore metadataStore = new InMemoryMetadataStore();
    private final HousekeepService housekeepService = new HousekeepService(storageProvider, metadataStore);

    @Test
    void rotatesSessionsCompletedBeforeCutoff() throws IOException {
        Instant now = Instant.now();
        BackupSession old = session("ldap-old", now.minus(10, ChronoUnit.DAYS));
        BackupSession recent = session("ldap-recent", now.minus(1, ChronoUnit.DAYS));
        metadataStore.save(old);
        metadataStore.save(recent);
        storageProvider.content.put("ldap-old/alice@example.com.ldiff", new byte[0]);
        storageProvider.content.put("ldap-recent/bob@example.com.ldiff", new byte[0]);

        List<BackupSession> removed = housekeepService.rotateOldSessions(7);

        assertEquals(List.of(old), removed);
        assertEquals(Optional.empty(), metadataStore.findSession("ldap-old"));
        assertTrue(metadataStore.findSession("ldap-recent").isPresent());
        assertTrue(storageProvider.deletedSessions.contains("ldap-old"));
        assertTrue(!storageProvider.deletedSessions.contains("ldap-recent"));
        assertEquals(1, metadataStore.vacuumCalls);
    }

    @Test
    void rotateOldSessionsRejectsNegativeDays() {
        assertThrows(IllegalArgumentException.class, () -> housekeepService.rotateOldSessions(-1));
    }

    @Test
    void continuesPastAMidBatchFailureAndStillVacuums() throws IOException {
        Instant now = Instant.now();
        BackupSession failing = session("ldap-fail", now.minus(10, ChronoUnit.DAYS));
        BackupSession ok = session("ldap-ok", now.minus(10, ChronoUnit.DAYS));
        metadataStore.save(failing);
        metadataStore.save(ok);
        storageProvider.content.put("ldap-fail/alice@example.com.ldiff", new byte[0]);
        storageProvider.content.put("ldap-ok/bob@example.com.ldiff", new byte[0]);
        storageProvider.failOnDelete.add("ldap-fail");

        List<BackupSession> removed = housekeepService.rotateOldSessions(7);

        assertEquals(List.of(ok), removed);
        assertTrue(storageProvider.content.containsKey("ldap-fail/alice@example.com.ldiff"));
        assertTrue(storageProvider.deletedSessions.contains("ldap-ok"));
        assertTrue(metadataStore.findSession("ldap-fail").isPresent());
        assertEquals(1, metadataStore.vacuumCalls);
    }

    @Test
    void withoutChainPreservationAnExpiredFullIsRemovedEvenWhenItsIncrementalsAreRecent() throws IOException {
        Instant now = Instant.now();
        BackupSession full = session("full-old", BackupType.FULL, now.minus(10, ChronoUnit.DAYS));
        BackupSession inc = session("inc-recent", BackupType.INCREMENTAL, now.minus(1, ChronoUnit.DAYS));
        metadataStore.save(full);
        metadataStore.save(inc);

        List<BackupSession> removed = housekeepService.rotateOldSessions(7, false);

        assertEquals(List.of(full), removed);
        assertTrue(metadataStore.findSession("inc-recent").isPresent());
    }

    @Test
    void keepsAnExpiredFullAndItsExpiredIncrementalsWhileTheLastIncrementalIsUnexpired() throws IOException {
        Instant now = Instant.now();
        BackupSession full = session("full-old", BackupType.FULL, now.minus(10, ChronoUnit.DAYS));
        BackupSession oldInc = session("inc-old", BackupType.INCREMENTAL, now.minus(9, ChronoUnit.DAYS));
        BackupSession recentInc = session("inc-recent", BackupType.INCREMENTAL, now.minus(1, ChronoUnit.DAYS));
        metadataStore.save(full);
        metadataStore.save(oldInc);
        metadataStore.save(recentInc);

        List<BackupSession> removed = housekeepService.rotateOldSessions(7, true);

        assertEquals(List.of(), removed);
        assertTrue(metadataStore.findSession("full-old").isPresent());
        assertTrue(metadataStore.findSession("inc-old").isPresent());
        assertTrue(metadataStore.findSession("inc-recent").isPresent());
        assertEquals(1, metadataStore.vacuumCalls);
    }

    @Test
    void removesAWholeChainOnceItsLastIncrementalBeforeTheNextFullExpires() throws IOException {
        Instant now = Instant.now();
        BackupSession oldFull = session("full-old", BackupType.FULL, now.minus(20, ChronoUnit.DAYS));
        BackupSession oldInc = session("inc-old", BackupType.INCREMENTAL, now.minus(15, ChronoUnit.DAYS));
        BackupSession newFull = session("full-new", BackupType.FULL, now.minus(10, ChronoUnit.DAYS));
        BackupSession newInc = session("inc-new", BackupType.INCREMENTAL, now.minus(1, ChronoUnit.DAYS));
        metadataStore.save(oldFull);
        metadataStore.save(oldInc);
        metadataStore.save(newFull);
        metadataStore.save(newInc);

        List<BackupSession> removed = housekeepService.rotateOldSessions(7, true);

        assertEquals(Set.of(oldFull, oldInc), Set.copyOf(removed));
        assertTrue(metadataStore.findSession("full-new").isPresent());
        assertTrue(metadataStore.findSession("inc-new").isPresent());
    }

    @Test
    void aFailedOrInProgressFullDoesNotStartANewChain() throws IOException {
        Instant now = Instant.now();
        BackupSession full = session("full-old", BackupType.FULL, now.minus(20, ChronoUnit.DAYS));
        BackupSession failedFull = new BackupSession(
                "full-failed",
                BackupType.FULL,
                SessionStatus.FAILED,
                now.minus(15, ChronoUnit.DAYS),
                now.minus(15, ChronoUnit.DAYS),
                0L);
        BackupSession stuckFull = new BackupSession(
                "full-stuck", BackupType.FULL, SessionStatus.IN_PROGRESS, now.minus(12, ChronoUnit.DAYS), null, null);
        BackupSession inc = session("inc-recent", BackupType.INCREMENTAL, now.minus(1, ChronoUnit.DAYS));
        metadataStore.save(full);
        metadataStore.save(failedFull);
        metadataStore.save(stuckFull);
        metadataStore.save(inc);

        List<BackupSession> removed = housekeepService.rotateOldSessions(7, true);

        assertEquals(List.of(), removed);
        assertTrue(metadataStore.findSession("full-old").isPresent());
        assertTrue(metadataStore.findSession("full-failed").isPresent());
    }

    @Test
    void chainPreservationLeavesOtherSessionTypesOnPlainAgeRotation() throws IOException {
        Instant now = Instant.now();
        BackupSession ldap = session("ldap-old", now.minus(10, ChronoUnit.DAYS));
        BackupSession mbox = session("mbox-old", BackupType.MAILBOX, now.minus(10, ChronoUnit.DAYS));
        BackupSession inc = session("inc-recent", BackupType.INCREMENTAL, now.minus(1, ChronoUnit.DAYS));
        metadataStore.save(ldap);
        metadataStore.save(mbox);
        metadataStore.save(inc);

        List<BackupSession> removed = housekeepService.rotateOldSessions(7, true);

        assertEquals(Set.of(ldap, mbox), Set.copyOf(removed));
        assertTrue(metadataStore.findSession("inc-recent").isPresent());
    }

    @Test
    void cleanEmptyRemovesZeroByteFilesButKeepsTheSessionAndOtherContent() throws IOException {
        BackupSession session = session("ldap-full", Instant.now());
        metadataStore.save(session);
        metadataStore.recordAccountBackup(
                new BackupAccountRecord(null, "ldap-full", "alice@example.com", 1024L, Instant.now(), Instant.now()));
        storageProvider.content.put("ldap-full/alice@example.com.ldiff", new byte[] {1});
        storageProvider.content.put("ldap-full/bob@example.com.ldiff", new byte[0]);

        int removed = housekeepService.cleanEmpty();

        assertEquals(1, removed);
        assertTrue(metadataStore.findSession("ldap-full").isPresent());
        assertTrue(storageProvider.content.containsKey("ldap-full/alice@example.com.ldiff"));
        assertTrue(!storageProvider.content.containsKey("ldap-full/bob@example.com.ldiff"));
        assertTrue(!storageProvider.deletedSessions.contains("ldap-full"));
    }

    @Test
    void cleanEmptyCountsZeroByteFilesAcrossSessions() throws IOException {
        storageProvider.content.put("ldap-one/alice@example.com.ldiff", new byte[0]);
        storageProvider.content.put("ldap-two/bob@example.com.ldiff", new byte[0]);

        int removed = housekeepService.cleanEmpty();

        assertEquals(2, removed);
    }

    @Test
    void cleanEmptyReturnsZeroWhenNothingIsEmpty() throws IOException {
        storageProvider.content.put("ldap-full/alice@example.com.ldiff", new byte[] {1});

        int removed = housekeepService.cleanEmpty();

        assertEquals(0, removed);
        assertTrue(storageProvider.content.containsKey("ldap-full/alice@example.com.ldiff"));
    }

    @Test
    void freeSpaceRemovesNothingWhenThereIsEnough() throws IOException {
        store("ldap-1", BackupType.LDAP, 9, "alice");
        store("ldap-2", BackupType.LDAP, 8, "alice");
        storageProvider.capacity = 30;

        SpaceRotationResult result = housekeepService.freeSpace(33);

        assertEquals(List.of(), result.removed());
        assertTrue(!result.belowMinimum());
        assertEquals(0, metadataStore.vacuumCalls);
    }

    @Test
    void freeSpaceDoesNothingWhenTheStorageHasNoLimit() throws IOException {
        store("ldap-1", BackupType.LDAP, 9, "alice");
        store("ldap-2", BackupType.LDAP, 8, "alice");

        SpaceRotationResult result = housekeepService.freeSpace(33);

        assertEquals(List.of(), result.removed());
        assertTrue(result.freeBytes().isEmpty());
        assertTrue(!result.belowMinimum());
    }

    @Test
    void freeSpaceRejectsAPercentageOutsideZeroToOneHundred() {
        assertThrows(IllegalArgumentException.class, () -> housekeepService.freeSpace(-1));
        assertThrows(IllegalArgumentException.class, () -> housekeepService.freeSpace(101));
    }

    @Test
    void freeSpaceReportsWhenItCannotFreeEnough() throws IOException {
        store("ldap-1", BackupType.LDAP, 9, "alice");
        storageProvider.capacity = 200;

        SpaceRotationResult result = housekeepService.freeSpace(97);

        assertEquals(List.of(), result.removed());
        assertEquals(194, result.minimumFreeBytes());
        assertTrue(result.belowMinimum());
    }

    @Test
    void freeSpaceRemovesTheOldestBackupsOnlyUntilThereIsEnough() throws IOException {
        for (int i = 1; i <= 4; i++) {
            store("ldap-" + i, BackupType.LDAP, 10 - i, "alice");
        }

        assertEquals(List.of("ldap-1", "ldap-2"), freeWhenFull(50));
        assertEquals(1, metadataStore.vacuumCalls);
    }

    @Test
    void freeSpaceRemovesAChainFromItsLastIncrementalBackToItsFull() throws IOException {
        store("full-1", BackupType.FULL, 9, "alice");
        store("inc-1", BackupType.INCREMENTAL, 8, "alice");
        store("inc-2", BackupType.INCREMENTAL, 7, "alice");
        store("full-2", BackupType.FULL, 6, "alice");
        store("inc-3", BackupType.INCREMENTAL, 5, "alice");

        assertEquals(List.of("inc-2"), freeWhenFull(20));
        assertEquals(List.of("inc-1", "full-1"), freeWhenFull(100));
        assertTrue(metadataStore.findSession("full-2").isPresent());
        assertTrue(metadataStore.findSession("inc-3").isPresent());
    }

    @Test
    void freeSpaceKeepsAFullThatANewerOneDoesNotReplaceForEveryAccount() throws IOException {
        store("full-all", BackupType.FULL, 9, "alice", "bob");
        store("inc-all", BackupType.INCREMENTAL, 8, "alice", "bob");
        store("inc-alice", BackupType.INCREMENTAL, 7, "alice");
        store("full-alice", BackupType.FULL, 6, "alice");

        assertEquals(List.of("inc-alice"), freeWhenFull(100));
    }

    @Test
    void freeSpaceKeepsAFullUntilBothItsMailboxAndLdapPartsHaveANewerCopy() throws IOException {
        store("full-1", BackupType.FULL, 9, "alice");
        store("mbox-1", BackupType.MAILBOX, 8, "alice");
        assertEquals(List.of(), freeWhenFull(100));

        store("ldap-1", BackupType.LDAP, 7, "alice");
        assertEquals(List.of("full-1"), freeWhenFull(100));
    }

    @Test
    void freeSpaceNeverCountsASessionWithoutFilesAsANewerCopy() throws IOException {
        store("full-1", BackupType.FULL, 9, "alice");
        store("full-ghost", BackupType.FULL, 8, "alice");
        storageProvider.content.remove("full-ghost/alice");

        assertEquals(List.of(), freeWhenFull(100));
    }

    @Test
    void freeSpaceRemovesFailedSessionsThatSavedNothingFirst() throws IOException {
        store("ldap-1", BackupType.LDAP, 9, "alice");
        store("ldap-2", BackupType.LDAP, 8, "alice");
        Instant at = Instant.now().minus(1, ChronoUnit.DAYS);
        metadataStore.save(new BackupSession("full-failed", BackupType.FULL, SessionStatus.FAILED, at, at, 0L));
        storageProvider.content.put("full-failed/partial", new byte[10]);

        assertEquals(List.of("full-failed"), freeWhenFull(33));
    }

    @Test
    void freeSpaceKeepsRunningSessionsAndFinishedOnesWithNoRecordedAccounts() throws IOException {
        Instant at = Instant.now().minus(1, ChronoUnit.DAYS);
        metadataStore.save(session("ldap-unknown", at));
        metadataStore.save(
                new BackupSession("ldap-running", BackupType.LDAP, SessionStatus.IN_PROGRESS, at, null, null));
        storageProvider.content.put("ldap-unknown/a", new byte[10]);
        storageProvider.content.put("ldap-running/a", new byte[10]);

        assertEquals(List.of(), freeWhenFull(100));
    }

    @Test
    void freeSpaceKeepsAFullWhenItsIncrementalCannotBeRemoved() throws IOException {
        store("full-1", BackupType.FULL, 9, "alice");
        store("inc-1", BackupType.INCREMENTAL, 8, "alice");
        store("full-2", BackupType.FULL, 7, "alice");
        storageProvider.failOnDelete.add("inc-1");

        assertEquals(List.of(), freeWhenFull(100));
    }

    @Test
    void freeSpaceDoesNotOverDeleteWhenTheStorageFreesSpaceLate() throws IOException {
        for (int i = 1; i <= 4; i++) {
            store("ldap-" + i, BackupType.LDAP, 10 - i, "alice");
        }
        storageProvider.freesSpaceOnDelete = false;

        assertEquals(List.of("ldap-1"), freeWhenFull(25));
    }

    /** Runs with no space left at all. Every stored account takes 10 bytes. */
    private List<String> freeWhenFull(int minimumFreePercent) throws IOException {
        storageProvider.capacity =
                storageProvider.content.values().stream().mapToLong(bytes -> bytes.length).sum();
        SpaceRotationResult result = housekeepService.freeSpace(minimumFreePercent);
        return result.removed().stream().map(BackupSession::sessionId).toList();
    }

    private void store(String sessionId, BackupType type, int daysAgo, String... accounts) {
        Instant at = Instant.now().minus(daysAgo, ChronoUnit.DAYS);
        metadataStore.save(session(sessionId, type, at));
        for (String account : accounts) {
            metadataStore.recordAccountBackup(new BackupAccountRecord(null, sessionId, account, 10L, at, at));
            storageProvider.content.put(sessionId + "/" + account, new byte[10]);
        }
    }

    private static BackupSession session(String sessionId, Instant completedAt) {
        return session(sessionId, BackupType.LDAP, completedAt);
    }

    private static BackupSession session(String sessionId, BackupType type, Instant completedAt) {
        return new BackupSession(
                sessionId, type, SessionStatus.FINISHED, completedAt.minusSeconds(60), completedAt, 1024L);
    }

    private static final class InMemoryStorageProvider implements StorageProvider {
        final Map<String, byte[]> content = new LinkedHashMap<>();
        final Set<String> deletedSessions = new java.util.HashSet<>();
        final Set<String> failOnDelete = new java.util.HashSet<>();
        long capacity = -1;
        boolean freesSpaceOnDelete = true;

        @Override
        public OutputStream openWrite(String sessionId, String account, String suffix) {
            throw new UnsupportedOperationException();
        }

        @Override
        public InputStream openRead(String sessionId, String account, String suffix) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean exists(String sessionId, String account, String suffix) {
            return content.containsKey(sessionId + "/" + account + "." + suffix);
        }

        @Override
        public boolean sessionExists(String sessionId) {
            return content.keySet().stream().anyMatch(key -> key.startsWith(sessionId + "/"));
        }

        @Override
        public long sizeOfAccount(String sessionId, String account) {
            throw new UnsupportedOperationException();
        }

        @Override
        public long sizeOfSession(String sessionId) {
            return content.entrySet().stream()
                    .filter(entry -> entry.getKey().startsWith(sessionId + "/"))
                    .mapToLong(entry -> entry.getValue().length)
                    .sum();
        }

        @Override
        public OptionalLong usableSpace() {
            if (capacity < 0) {
                return OptionalLong.empty();
            }
            long used = content.values().stream().mapToLong(bytes -> bytes.length).sum();
            return OptionalLong.of(freesSpaceOnDelete ? capacity - used : 0);
        }

        @Override
        public OptionalLong totalSpace() {
            return capacity < 0 ? OptionalLong.empty() : OptionalLong.of(capacity);
        }

        @Override
        public void deleteSession(String sessionId) throws IOException {
            if (failOnDelete.contains(sessionId)) {
                throw new IOException("simulated failure deleting " + sessionId);
            }
            deletedSessions.add(sessionId);
            content.keySet().removeIf(key -> key.startsWith(sessionId + "/"));
        }

        @Override
        public int deleteEmptyFiles() {
            List<String> empty =
                    content.entrySet().stream()
                            .filter(entry -> entry.getValue().length == 0)
                            .map(Map.Entry::getKey)
                            .toList();
            empty.forEach(content::remove);
            return empty.size();
        }
    }

    private static final class InMemoryMetadataStore implements MetadataStore {
        final Map<String, BackupSession> sessions = new LinkedHashMap<>();
        final Map<String, List<BackupAccountRecord>> accounts = new LinkedHashMap<>();
        int vacuumCalls = 0;

        @Override
        public void save(BackupSession session) {
            sessions.put(session.sessionId(), session);
        }

        @Override
        public Optional<BackupSession> findSession(String sessionId) {
            return Optional.ofNullable(sessions.get(sessionId));
        }

        @Override
        public List<BackupSession> listSessions() {
            return List.copyOf(sessions.values());
        }

        @Override
        public List<BackupSession> findSessionsCompletedBefore(Instant cutoff) {
            return sessions.values().stream()
                    .filter(s -> s.completedAt() != null && s.completedAt().isBefore(cutoff))
                    .toList();
        }

        @Override
        public void deleteSession(String sessionId) {
            sessions.remove(sessionId);
            accounts.remove(sessionId);
        }

        @Override
        public int truncate() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void recordAccountBackup(BackupAccountRecord record) {
            accounts.computeIfAbsent(record.sessionId(), k -> new ArrayList<>()).add(record);
        }

        @Override
        public List<BackupAccountRecord> findAccountsForSession(String sessionId) {
            return accounts.getOrDefault(sessionId, List.of());
        }

        @Override
        public Optional<Instant> lastSuccessfulBackupTime(String email) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean backedUpSince(String identifier, BackupType type, Instant since) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void vacuum() {
            vacuumCalls++;
        }
    }
}
