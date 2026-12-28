package io.zmbackup.core.service;

import io.zmbackup.core.domain.BackupAccountRecord;
import io.zmbackup.core.domain.BackupSession;
import io.zmbackup.core.domain.BackupType;
import io.zmbackup.core.domain.SessionStatus;
import io.zmbackup.core.domain.SpaceRotationResult;
import io.zmbackup.core.port.MetadataStore;
import io.zmbackup.core.port.StorageProvider;
import java.io.IOException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

public class HousekeepService {

    private static final Logger LOG = Logger.getLogger(HousekeepService.class.getName());

    private final StorageProvider storageProvider;
    private final MetadataStore metadataStore;

    public HousekeepService(StorageProvider storageProvider, MetadataStore metadataStore) {
        this.storageProvider = Objects.requireNonNull(storageProvider, "storageProvider must not be null");
        this.metadataStore = Objects.requireNonNull(metadataStore, "metadataStore must not be null");
    }

    public List<BackupSession> rotateOldSessions(int days) throws IOException {
        return rotateOldSessions(days, false);
    }

    public List<BackupSession> rotateOldSessions(int days, boolean preserveIncrementalChains) throws IOException {
        if (days < 0) {
            throw new IllegalArgumentException("days must not be negative");
        }
        Instant cutoff = Instant.now().minus(days, ChronoUnit.DAYS);
        List<BackupSession> old = metadataStore.findSessionsCompletedBefore(cutoff);
        if (preserveIncrementalChains) {
            old = withoutUnexpiredChainMembers(old, cutoff);
        }
        List<BackupSession> removed = new ArrayList<>();
        for (BackupSession session : old) {
            if (remove(session)) {
                removed.add(session);
            }
        }
        metadataStore.vacuum();
        return removed;
    }

    private List<BackupSession> withoutUnexpiredChainMembers(List<BackupSession> old, Instant cutoff)
            throws IOException {
        Set<String> retained = new HashSet<>();
        for (List<BackupSession> chain : incrementalChains(metadataStore.listSessions())) {
            if (!chainExpired(chain, cutoff)) {
                chain.forEach(member -> retained.add(member.sessionId()));
            }
        }
        return old.stream()
                .filter(session -> !retained.contains(session.sessionId()))
                .toList();
    }

    private static List<List<BackupSession>> incrementalChains(List<BackupSession> sessions) {
        List<BackupSession> ordered = sessions.stream()
                .filter(session -> session.type() == BackupType.FULL || session.type() == BackupType.INCREMENTAL)
                .sorted(Comparator.comparing(BackupSession::startedAt).thenComparing(BackupSession::sessionId))
                .toList();
        List<List<BackupSession>> chains = new ArrayList<>();
        List<BackupSession> current = new ArrayList<>();
        for (BackupSession session : ordered) {
            if (startsNewChain(session) && !current.isEmpty()) {
                chains.add(current);
                current = new ArrayList<>();
            }
            current.add(session);
        }
        if (!current.isEmpty()) {
            chains.add(current);
        }
        return chains;
    }

    /**
     * A full backup that failed does not start a chain, because later incrementals still need the last good
     * one.
     */
    private static boolean startsNewChain(BackupSession session) {
        return session.type() == BackupType.FULL && session.status() == SessionStatus.FINISHED;
    }

    private static boolean chainExpired(List<BackupSession> chain, Instant cutoff) {
        return chain.stream()
                .map(BackupSession::completedAt)
                .filter(Objects::nonNull)
                .allMatch(completedAt -> completedAt.isBefore(cutoff));
    }

    /**
     * Removes the oldest backups, whatever their age, until minimumFreePercent of the whole storage is
     * free. Backups that are still the newest copy of something are never removed, even if that leaves less
     * space than asked for.
     */
    public SpaceRotationResult freeSpace(int minimumFreePercent) throws IOException {
        if (minimumFreePercent < 0 || minimumFreePercent > 100) {
            throw new IllegalArgumentException("minimumFreePercent must be between 0 and 100");
        }
        OptionalLong total = storageProvider.totalSpace();
        OptionalLong initial = storageProvider.usableSpace();
        if (total.isEmpty() || initial.isEmpty()) {
            return new SpaceRotationResult(List.of(), OptionalLong.empty(), 0);
        }
        long minimumFreeBytes = percentOf(total.getAsLong(), minimumFreePercent);
        if (initial.getAsLong() >= minimumFreeBytes) {
            return new SpaceRotationResult(List.of(), initial, minimumFreeBytes);
        }
        long free = initial.getAsLong();
        long deletedBytes = 0;
        List<BackupSession> removed = new ArrayList<>();
        for (List<BackupSession> group : removableGroups()) {
            for (BackupSession session : group) {
                if (free >= minimumFreeBytes) {
                    break;
                }
                OptionalLong size = removeAndMeasure(session);
                if (size.isEmpty()) {
                    // Going on would remove the full backup that this incremental builds on.
                    break;
                }
                removed.add(session);
                deletedBytes += size.getAsLong();
                // A NAS may free space late, or keep it for snapshots. Trusting only the measured value
                // would then remove far more backups than needed.
                free = Math.max(
                        storageProvider.usableSpace().orElse(0), initial.getAsLong() + deletedBytes);
            }
        }
        if (!removed.isEmpty()) {
            metadataStore.vacuum();
        }
        return new SpaceRotationResult(removed, OptionalLong.of(free), minimumFreeBytes);
    }

    /** Divides first, because total * percent could overflow on a very large storage. */
    private static long percentOf(long total, int percent) {
        return total / 100 * percent + total % 100 * percent / 100;
    }

    /**
     * What may be removed to free space, in removal order: failed sessions that saved nothing, then the oldest
     * backups. Each chain goes from its last incremental back to its full backup, so stopping halfway never
     * leaves incrementals without their full.
     */
    private List<List<BackupSession>> removableGroups() throws IOException {
        List<BackupSession> stored = new ArrayList<>();
        for (BackupSession session : metadataStore.listSessions()) {
            // A session without files frees nothing, and must not count as a newer copy of a real one.
            if (session.completedAt() != null && storageProvider.sessionExists(session.sessionId())) {
                stored.add(session);
            }
        }
        stored.sort(Comparator.comparing(BackupSession::startedAt).thenComparing(BackupSession::sessionId));

        Set<String> needed = new HashSet<>();
        List<List<BackupSession>> worthless = new ArrayList<>();
        Set<ContentKey> newerCopies = new HashSet<>();
        for (int i = stored.size() - 1; i >= 0; i--) {
            BackupSession session = stored.get(i);
            List<BackupAccountRecord> accounts = metadataStore.findAccountsForSession(session.sessionId());
            if (accounts.isEmpty()) {
                if (session.status() == SessionStatus.FAILED) {
                    worthless.add(0, List.of(session));
                }
                // If it finished, there is no way to tell what it holds, so it is kept.
                needed.add(session.sessionId());
            }
            for (BackupAccountRecord account : accounts) {
                if (isNewestCopy(session.type(), account.email(), newerCopies)) {
                    needed.add(session.sessionId());
                }
            }
        }

        List<List<BackupSession>> groups = new ArrayList<>(incrementalChains(stored));
        stored.stream()
                .filter(session -> session.type() != BackupType.FULL && session.type() != BackupType.INCREMENTAL)
                .forEach(session -> groups.add(List.of(session)));
        groups.sort(Comparator.comparing(group -> group.get(0).startedAt()));

        List<List<BackupSession>> result = new ArrayList<>(worthless);
        for (List<BackupSession> group : groups) {
            List<BackupSession> removable = new ArrayList<>();
            for (int i = group.size() - 1; i >= 0; i--) {
                if (!needed.contains(group.get(i).sessionId())) {
                    removable.add(group.get(i));
                }
            }
            result.add(removable);
        }
        return result;
    }

    private record ContentKey(BackupType content, String identifier) {}

    /**
     * Must be called from the newest session to the oldest. This works per account because a full backup may
     * cover only a few accounts, or fail for some, and then does not replace the older one for the others.
     */
    private static boolean isNewestCopy(BackupType type, String identifier, Set<ContentKey> newerCopies) {
        return switch (type) {
            // Not short-circuited: a full backup is a copy of both.
            case FULL -> newerCopies.add(new ContentKey(BackupType.MAILBOX, identifier))
                    | newerCopies.add(new ContentKey(BackupType.LDAP, identifier));
            // Needed until a newer backup of the whole mailbox exists, but does not replace one itself.
            case INCREMENTAL -> !newerCopies.contains(new ContentKey(BackupType.MAILBOX, identifier));
            case MAILBOX, LDAP, ALIAS, DISTRIBUTION_LIST, SIGNATURE, DOMAIN, SERVER_CONFIG, SELF ->
                    newerCopies.add(new ContentKey(type, identifier));
        };
    }

    private OptionalLong removeAndMeasure(BackupSession session) {
        long size;
        try {
            size = storageProvider.sizeOfSession(session.sessionId());
        } catch (IOException e) {
            LOG.log(Level.WARNING, "Failed to measure backup session " + session.sessionId(), e);
            return OptionalLong.empty();
        }
        return remove(session) ? OptionalLong.of(size) : OptionalLong.empty();
    }

    public int cleanEmpty() throws IOException {
        return storageProvider.deleteEmptyFiles();
    }

    /**
     * Files first, then the record. If the files cannot be deleted, the session still shows in the list and
     * can be tried again. The other way round, backups holding password hashes could stay on disk with
     * nothing pointing to them. A failure does not stop the other sessions from being removed.
     */
    private boolean remove(BackupSession session) {
        try {
            storageProvider.deleteSession(session.sessionId());
            metadataStore.deleteSession(session.sessionId());
            return true;
        } catch (IOException e) {
            LOG.log(Level.WARNING, "Failed to remove backup session " + session.sessionId(), e);
            return false;
        }
    }
}
