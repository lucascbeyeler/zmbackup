package io.zmbackup.local;

import io.zmbackup.core.domain.BackupAccountRecord;
import io.zmbackup.core.domain.BackupSession;
import io.zmbackup.core.domain.BackupType;
import io.zmbackup.core.domain.HumanReadableSize;
import io.zmbackup.core.domain.SessionStatus;
import io.zmbackup.core.port.MetadataStore;
import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * Keeps session records in SQLite. One connection is shared for the whole run and guarded by a lock, because
 * parallel backups with a connection each would fight over SQLite's single write lock.
 */
public class SqliteMetadataStore implements MetadataStore, Closeable {

    private static final Logger LOG = Logger.getLogger(SqliteMetadataStore.class.getName());

    private static final DateTimeFormatter LEGACY_BASH_TOOL_DATETIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private static final String CREATE_BACKUP_SESSION =
            """
            create table if not exists backup_session(
              sessionID varchar primary key,
              initial_date timestamp not null,
              conclusion_date timestamp,
              size integer,
              type varchar not null,
              status varchar not null
            )
            """;

    private static final String CREATE_BACKUP_ACCOUNT =
            """
            create table if not exists backup_account(
              id integer primary key autoincrement,
              sessionID varchar not null,
              account_size integer not null default 0,
              email varchar not null,
              initial_date timestamp not null,
              conclusion_date timestamp,
              foreign key (sessionID) references backup_session(sessionID)
            )
            """;

    private static final String CREATE_INDEX_BACKUP_ACCOUNT_EMAIL =
            "create index if not exists idx_backup_account_email on backup_account(email)";

    private static final String CREATE_INDEX_BACKUP_ACCOUNT_SESSION_ID =
            "create index if not exists idx_backup_account_sessionID on backup_account(sessionID)";

    /** In-memory databases, used in tests. They are not real files, so they get no file permissions. */
    private static final String SQLITE_URI_PREFIX = "file:";

    private final ReentrantLock lock = new ReentrantLock();
    private final Connection connection;

    public SqliteMetadataStore(Path databaseFile) throws IOException {
        if (!databaseFile.toString().startsWith(SQLITE_URI_PREFIX)) {
            hardenDatabaseFile(databaseFile);
        }
        try {
            this.connection = openConnection("jdbc:sqlite:" + databaseFile);
            try (Statement statement = connection.createStatement()) {
                statement.execute(CREATE_BACKUP_SESSION);
                statement.execute(CREATE_BACKUP_ACCOUNT);
                statement.execute(CREATE_INDEX_BACKUP_ACCOUNT_EMAIL);
                statement.execute(CREATE_INDEX_BACKUP_ACCOUNT_SESSION_ID);
            }
        } catch (SQLException e) {
            throw new IOException(e);
        }
    }

    /** Creates the file before SQLite does, so it is never readable by others, not even for a moment. */
    private static void hardenDatabaseFile(Path databaseFile) throws IOException {
        Path parent = databaseFile.toAbsolutePath().getParent();
        if (parent != null) {
            PosixFileHardening.createDirectories(parent);
        }
        if (Files.exists(databaseFile)) {
            PosixFileHardening.restrictExistingFile(databaseFile);
        } else {
            PosixFileHardening.createFile(databaseFile);
        }
    }

    @Override
    public void save(BackupSession session) throws IOException {
        String sql =
                """
                insert or replace into backup_session(sessionID, initial_date, conclusion_date, size, type, status)
                values (?, ?, ?, ?, ?, ?)
                """;
        lock.lock();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, session.sessionId());
            statement.setString(2, toDb(session.startedAt()));
            statement.setString(3, toDb(session.completedAt()));
            if (session.size() != null) {
                statement.setLong(4, session.size());
            } else {
                statement.setNull(4, Types.BIGINT);
            }
            statement.setString(5, session.type().sessionPrefix());
            statement.setString(6, session.status().dbValue());
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IOException(e);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<BackupSession> findSession(String sessionId) throws IOException {
        String sql =
                "select sessionID, initial_date, conclusion_date, size, typeof(size) as size_kind, type, status "
                        + "from backup_session where sessionID = ?";
        lock.lock();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sessionId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? Optional.of(mapSession(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IOException(e);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<BackupSession> listSessions() throws IOException {
        String sql = "select sessionID, initial_date, conclusion_date, size, typeof(size) as size_kind, type, status "
                + "from backup_session";
        lock.lock();
        try (Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(sql)) {
            List<BackupSession> sessions = new ArrayList<>();
            while (rs.next()) {
                sessions.add(mapSession(rs));
            }
            return sessions;
        } catch (SQLException e) {
            throw new IOException(e);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<BackupSession> findSessionsCompletedBefore(Instant cutoff) throws IOException {
        String sql =
                "select sessionID, initial_date, conclusion_date, size, typeof(size) as size_kind, type, status "
                        + "from backup_session where conclusion_date is not null and conclusion_date < ?";
        lock.lock();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, toDb(cutoff));
            try (ResultSet rs = statement.executeQuery()) {
                List<BackupSession> sessions = new ArrayList<>();
                while (rs.next()) {
                    sessions.add(mapSession(rs));
                }
                return sessions;
            }
        } catch (SQLException e) {
            throw new IOException(e);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void deleteSession(String sessionId) throws IOException {
        lock.lock();
        try {
            try (PreparedStatement deleteAccounts =
                    connection.prepareStatement("delete from backup_account where sessionID = ?")) {
                deleteAccounts.setString(1, sessionId);
                deleteAccounts.executeUpdate();
            }
            try (PreparedStatement deleteSession =
                    connection.prepareStatement("delete from backup_session where sessionID = ?")) {
                deleteSession.setString(1, sessionId);
                deleteSession.executeUpdate();
            }
        } catch (SQLException e) {
            throw new IOException(e);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int truncate() throws IOException {
        lock.lock();
        try (Statement statement = connection.createStatement()) {
            int removed;
            try (ResultSet rs = statement.executeQuery("select count(*) from backup_session")) {
                rs.next();
                removed = rs.getInt(1);
            }
            statement.execute("delete from backup_account");
            statement.execute("delete from backup_session");
            statement.execute("VACUUM");
            return removed;
        } catch (SQLException e) {
            throw new IOException(e);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void vacuum() throws IOException {
        lock.lock();
        try (Statement statement = connection.createStatement()) {
            statement.execute("VACUUM");
        } catch (SQLException e) {
            throw new IOException(e);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int migrateLegacyRows() throws IOException {
        lock.lock();
        try {
            int converted = normalizeLegacySessionRows();
            converted += normalizeLegacyAccountRows();
            converted += normalizeSessionSizeColumn();
            converted += normalizeAccountSizeColumn();
            return converted;
        } catch (SQLException e) {
            throw new IOException(e);
        } finally {
            lock.unlock();
        }
    }

    /**
     * "create table if not exists" never changes the type of an existing column, so an old text column has to
     * be replaced. Even then, SQLite can hold text in an integer column, so each value is checked too.
     */
    private int normalizeSessionSizeColumn() throws SQLException {
        int converted = 0;
        if (isTextColumn("backup_session", "size")) {
            try (Statement statement = connection.createStatement()) {
                statement.execute("alter table backup_session rename column size to size_legacy");
                statement.execute("alter table backup_session add column size integer");
            }
            List<Object[]> rows = new ArrayList<>();
            try (Statement statement = connection.createStatement();
                    ResultSet rs = statement.executeQuery("select sessionID, size_legacy from backup_session")) {
                while (rs.next()) {
                    rows.add(new Object[] {rs.getString("sessionID"), rs.getString("size_legacy")});
                }
            }
            try (PreparedStatement update =
                    connection.prepareStatement("update backup_session set size = ? where sessionID = ?")) {
                for (Object[] row : rows) {
                    String legacyValue = (String) row[1];
                    if (legacyValue == null) {
                        continue;
                    }
                    update.setLong(1, parseLegacySize(legacyValue));
                    update.setString(2, (String) row[0]);
                    update.executeUpdate();
                    converted++;
                }
            }
            try (Statement statement = connection.createStatement()) {
                statement.execute("alter table backup_session drop column size_legacy");
            }
        }

        List<Object[]> textRows = new ArrayList<>();
        try (Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(
                        "select sessionID, size from backup_session where typeof(size) = 'text'")) {
            while (rs.next()) {
                textRows.add(new Object[] {rs.getString("sessionID"), rs.getString("size")});
            }
        }
        try (PreparedStatement update =
                connection.prepareStatement("update backup_session set size = ? where sessionID = ?")) {
            for (Object[] row : textRows) {
                update.setLong(1, parseLegacySize((String) row[1]));
                update.setString(2, (String) row[0]);
                update.executeUpdate();
                converted++;
            }
        }
        return converted;
    }

    private int normalizeAccountSizeColumn() throws SQLException {
        int converted = 0;
        if (isTextColumn("backup_account", "account_size")) {
            try (Statement statement = connection.createStatement()) {
                statement.execute("alter table backup_account rename column account_size to account_size_legacy");
                statement.execute("alter table backup_account add column account_size integer not null default 0");
            }
            List<Object[]> rows = new ArrayList<>();
            try (Statement statement = connection.createStatement();
                    ResultSet rs = statement.executeQuery("select id, account_size_legacy from backup_account")) {
                while (rs.next()) {
                    rows.add(new Object[] {rs.getLong("id"), rs.getString("account_size_legacy")});
                }
            }
            try (PreparedStatement update =
                    connection.prepareStatement("update backup_account set account_size = ? where id = ?")) {
                for (Object[] row : rows) {
                    String legacyValue = (String) row[1];
                    if (legacyValue == null) {
                        continue;
                    }
                    update.setLong(1, parseLegacySize(legacyValue));
                    update.setLong(2, (Long) row[0]);
                    update.executeUpdate();
                    converted++;
                }
            }
            try (Statement statement = connection.createStatement()) {
                statement.execute("alter table backup_account drop column account_size_legacy");
            }
        }

        List<Object[]> textRows = new ArrayList<>();
        try (Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(
                        "select id, account_size from backup_account where typeof(account_size) = 'text'")) {
            while (rs.next()) {
                textRows.add(new Object[] {rs.getLong("id"), rs.getString("account_size")});
            }
        }
        try (PreparedStatement update =
                connection.prepareStatement("update backup_account set account_size = ? where id = ?")) {
            for (Object[] row : textRows) {
                update.setLong(1, parseLegacySize((String) row[1]));
                update.setLong(2, (Long) row[0]);
                update.executeUpdate();
                converted++;
            }
        }
        return converted;
    }

    private static long parseLegacySize(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException notPlainNumber) {
            return HumanReadableSize.parseApprox(value);
        }
    }

    private boolean isTextColumn(String table, String column) throws SQLException {
        String pragmaSql = "backup_session".equals(table)
                ? "PRAGMA table_info(backup_session)"
                : "PRAGMA table_info(backup_account)";
        try (Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(pragmaSql)) {
            while (rs.next()) {
                if (column.equalsIgnoreCase(rs.getString("name"))) {
                    String type = rs.getString("type");
                    return type != null && type.toLowerCase(Locale.ROOT).contains("char");
                }
            }
        }
        return false;
    }

    private int normalizeLegacySessionRows() throws SQLException {
        List<String[]> rows = new ArrayList<>();
        try (Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(
                        "select sessionID, initial_date, conclusion_date, type from backup_session")) {
            while (rs.next()) {
                rows.add(new String[] {
                    rs.getString("sessionID"), rs.getString("initial_date"), rs.getString("conclusion_date"),
                    rs.getString("type")
                });
            }
        }

        int converted = 0;
        String updateSql =
                "update backup_session set initial_date = ?, conclusion_date = ?, type = ? where sessionID = ?";
        try (PreparedStatement update = connection.prepareStatement(updateSql)) {
            for (String[] row : rows) {
                String sessionId = row[0];
                String initialDate = row[1];
                String conclusionDate = row[2];
                String type = row[3];
                String normalizedType = normalizeLegacyType(sessionId, type);
                String normalizedInitial = normalizeLegacyTimestamp(sessionId, "initial_date", initialDate);
                String normalizedConclusion = normalizeLegacyTimestamp(sessionId, "conclusion_date", conclusionDate);
                if (normalizedType.equals(type)
                        && normalizedInitial.equals(initialDate)
                        && Objects.equals(normalizedConclusion, conclusionDate)) {
                    continue;
                }
                update.setString(1, normalizedInitial);
                update.setString(2, normalizedConclusion);
                update.setString(3, normalizedType);
                update.setString(4, sessionId);
                update.executeUpdate();
                converted++;
            }
        }
        return converted;
    }

    private int normalizeLegacyAccountRows() throws SQLException {
        List<String[]> rows = new ArrayList<>();
        try (Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(
                        "select id, sessionID, initial_date, conclusion_date from backup_account")) {
            while (rs.next()) {
                rows.add(new String[] {
                    rs.getString("id"), rs.getString("sessionID"), rs.getString("initial_date"),
                    rs.getString("conclusion_date")
                });
            }
        }

        int converted = 0;
        String updateSql = "update backup_account set initial_date = ?, conclusion_date = ? where id = ?";
        try (PreparedStatement update = connection.prepareStatement(updateSql)) {
            for (String[] row : rows) {
                String id = row[0];
                String sessionId = row[1];
                String initialDate = row[2];
                String conclusionDate = row[3];
                String normalizedInitial = normalizeLegacyTimestamp(sessionId, "initial_date", initialDate);
                String normalizedConclusion = normalizeLegacyTimestamp(sessionId, "conclusion_date", conclusionDate);
                if (normalizedInitial.equals(initialDate) && Objects.equals(normalizedConclusion, conclusionDate)) {
                    continue;
                }
                update.setString(1, normalizedInitial);
                update.setString(2, normalizedConclusion);
                update.setString(3, id);
                update.executeUpdate();
                converted++;
            }
        }
        return converted;
    }

    /** Takes the type from the session ID, so it works with any old label. */
    private static String normalizeLegacyType(String sessionId, String currentValue) {
        if (isKnownSessionPrefix(currentValue)) {
            return currentValue;
        }
        int dash = sessionId.indexOf('-');
        if (dash > 0) {
            String prefixFromSessionId = sessionId.substring(0, dash);
            if (isKnownSessionPrefix(prefixFromSessionId)) {
                return prefixFromSessionId;
            }
        }
        LOG.log(
                Level.WARNING,
                "Could not derive a known backup type for legacy session '" + sessionId + "' (type column was '"
                        + currentValue + "') - leaving it unchanged; run 'zmbackup list' to see the resulting error.");
        return currentValue;
    }

    private static boolean isKnownSessionPrefix(String value) {
        try {
            BackupType.fromSessionPrefix(value);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static String normalizeLegacyTimestamp(String sessionId, String column, String value) {
        if (value == null) {
            return null;
        }
        try {
            Instant.parse(value);
            return value;
        } catch (DateTimeParseException isoUnparsable) {
            try {
                return LocalDateTime.parse(value, LEGACY_BASH_TOOL_DATETIME)
                        .atZone(ZoneOffset.UTC)
                        .toInstant()
                        .toString();
            } catch (DateTimeParseException stillUnparsable) {
                LOG.log(
                        Level.WARNING,
                        "Could not normalize legacy timestamp '" + value + "' in " + column + " for session '"
                                + sessionId + "' - leaving it unchanged; run 'zmbackup list' to see the resulting"
                                + " error.");
                return value;
            }
        }
    }

    @Override
    public void recordAccountBackup(BackupAccountRecord record) throws IOException {
        String sql =
                "insert into backup_account (sessionID, account_size, email, initial_date, conclusion_date) "
                        + "values (?, ?, ?, ?, ?)";
        lock.lock();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, record.sessionId());
            statement.setLong(2, record.size());
            statement.setString(3, record.email());
            statement.setString(4, toDb(record.startedAt()));
            statement.setString(5, toDb(record.completedAt()));
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IOException(e);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<BackupAccountRecord> findAccountsForSession(String sessionId) throws IOException {
        String sql =
                "select id, sessionID, email, account_size, typeof(account_size) as account_size_kind, "
                        + "initial_date, conclusion_date from backup_account where sessionID = ?";
        lock.lock();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sessionId);
            try (ResultSet rs = statement.executeQuery()) {
                List<BackupAccountRecord> records = new ArrayList<>();
                while (rs.next()) {
                    records.add(mapAccount(rs));
                }
                return records;
            }
        } catch (SQLException e) {
            throw new IOException(e);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Counts accounts in FAILED sessions too: a session fails if any account does, but an account is only
     * recorded if its own backup worked.
     */
    @Override
    public Optional<Instant> lastSuccessfulBackupTime(String email) throws IOException {
        List<String> mailboxPrefixes = BackupType.mailboxSessionPrefixes();
        String prefixClause = mailboxPrefixes.stream()
                .map(prefix -> "ba.sessionID like ?")
                .collect(Collectors.joining(" or "));
        String sql =
                """
                select max(ba.conclusion_date) as last_backup
                from backup_account ba
                join backup_session bs on ba.sessionID = bs.sessionID
                where ba.email = ?
                  and bs.status != ?
                  and (%s)
                """
                        .formatted(prefixClause);
        lock.lock();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, email);
            statement.setString(2, SessionStatus.IN_PROGRESS.dbValue());
            int paramIndex = 3;
            for (String prefix : mailboxPrefixes) {
                statement.setString(paramIndex++, prefix + "%");
            }
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? Optional.ofNullable(fromDb(rs.getString("last_backup"))) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IOException(e);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean backedUpSince(String identifier, BackupType type, Instant since) throws IOException {
        List<String> conflictingPrefixes = type.conflictingSessionPrefixes();
        String prefixClause = conflictingPrefixes.stream()
                .map(prefix -> "ba.sessionID like ?")
                .collect(Collectors.joining(" or "));
        String sql =
                """
                select 1
                from backup_account ba
                where ba.email = ?
                  and ba.conclusion_date > ?
                  and (%s)
                limit 1
                """
                        .formatted(prefixClause);
        lock.lock();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, identifier);
            statement.setString(2, toDb(since));
            int paramIndex = 3;
            for (String prefix : conflictingPrefixes) {
                statement.setString(paramIndex++, prefix + "%");
            }
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw new IOException(e);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean supportsSelfBackup() {
        return true;
    }

    /**
     * Copying the file could miss recent changes that are still in SQLite's -wal file. VACUUM INTO gives a
     * complete copy. Its target must not exist yet, so it goes into a new temporary folder.
     */
    @Override
    public void exportSelfBackup(OutputStream destination) throws IOException {
        Path snapshotDir = PosixFileHardening.createTempDirectory("zmbackup-self-");
        Path snapshot = snapshotDir.resolve("sessions.sqlite3");
        try {
            lock.lock();
            try (PreparedStatement statement = connection.prepareStatement("VACUUM INTO ?")) {
                statement.setString(1, snapshot.toString());
                statement.execute();
            } catch (SQLException e) {
                throw new IOException(e);
            } finally {
                lock.unlock();
            }
            Files.copy(snapshot, destination);
        } finally {
            Files.deleteIfExists(snapshot);
            Files.deleteIfExists(snapshotDir);
        }
    }

    @Override
    public void close() throws IOException {
        lock.lock();
        try {
            connection.close();
        } catch (SQLException e) {
            throw new IOException(e);
        } finally {
            lock.unlock();
        }
    }

    private static Connection openConnection(String jdbcUrl) throws SQLException {
        Connection connection = DriverManager.getConnection(jdbcUrl);
        try (Statement statement = connection.createStatement()) {
            // Both are for other zmbackup processes: wait for a writer, and allow reading during a backup.
            statement.execute("PRAGMA busy_timeout = 5000");
            statement.execute("PRAGMA journal_mode = WAL");
        }
        return connection;
    }

    private static BackupSession mapSession(ResultSet rs) throws SQLException {
        String sessionId = rs.getString("sessionID");
        BackupType type;
        try {
            type = BackupType.fromSessionPrefix(rs.getString("type"));
        } catch (IllegalArgumentException e) {
            throw unreadableLegacyRow("backup_session", sessionId, "type", rs.getString("type"), e);
        }
        Instant initialDate;
        Instant conclusionDate;
        try {
            initialDate = fromDb(rs.getString("initial_date"));
            conclusionDate = fromDb(rs.getString("conclusion_date"));
        } catch (DateTimeParseException e) {
            throw unreadableLegacyRow(
                    "backup_session", sessionId, "initial_date/conclusion_date", rs.getString("initial_date"), e);
        }
        // getLong would not fail on text: it would read "10M" as 10.
        if ("text".equals(rs.getString("size_kind"))) {
            throw unreadableLegacyRow(
                    "backup_session",
                    sessionId,
                    "size",
                    rs.getString("size"),
                    new IllegalStateException("size is stored as a human-readable string instead of raw bytes"));
        }
        long size = rs.getLong("size");
        return new BackupSession(
                sessionId, type, SessionStatus.fromDbValue(rs.getString("status")), initialDate, conclusionDate,
                rs.wasNull() ? null : size);
    }

    private static SQLException unreadableLegacyRow(
            String table, String identifier, String column, String value, Exception cause) {
        return new SQLException(
                table + " row '" + identifier + "' has an unreadable " + column + " column ('" + value
                        + "') - this is very likely a bash-tool SESSION_TYPE=SQLITE3 database, or a zmbackup"
                        + " database from before the numeric-size fix, that was never normalized by"
                        + " 'zmbackup migrate'; run 'zmbackup migrate' against this workDir to fix it.",
                cause);
    }

    private static BackupAccountRecord mapAccount(ResultSet rs) throws SQLException {
        String sessionId = rs.getString("sessionID");
        String email = rs.getString("email");
        if ("text".equals(rs.getString("account_size_kind"))) {
            throw unreadableLegacyRow(
                    "backup_account",
                    sessionId + ":" + email,
                    "account_size",
                    rs.getString("account_size"),
                    new IllegalStateException(
                            "account_size is stored as a human-readable string instead of raw bytes"));
        }
        return new BackupAccountRecord(
                rs.getLong("id"),
                sessionId,
                email,
                rs.getLong("account_size"),
                fromDb(rs.getString("initial_date")),
                fromDb(rs.getString("conclusion_date")));
    }

    private static String toDb(Instant instant) {
        return instant == null ? null : instant.toString();
    }

    private static Instant fromDb(String value) {
        return value == null ? null : Instant.parse(value);
    }
}
