package io.zmbackup.app;

import io.zmbackup.app.config.ZimbraMailboxConfig;
import io.zmbackup.app.config.AppConfig;
import io.zmbackup.app.config.ConfigException;
import io.zmbackup.app.config.DynamoDbConfig;
import io.zmbackup.app.config.EmailNotifyLevel;
import io.zmbackup.app.config.MetadataBackend;
import io.zmbackup.app.config.S3Config;
import io.zmbackup.app.config.StorageBackend;
import io.zmbackup.app.config.YamlConfigLoader;
import io.zmbackup.aws.DynamoDBLock;
import io.zmbackup.aws.DynamoDBMetadataStore;
import io.zmbackup.aws.S3StorageProvider;
import io.zmbackup.core.domain.BackupType;
import io.zmbackup.core.domain.EmptyMailboxReport;
import io.zmbackup.core.domain.SessionStatus;
import io.zmbackup.core.port.AccountDiscovery;
import io.zmbackup.core.port.Blocklist;
import io.zmbackup.core.port.MetadataStore;
import io.zmbackup.core.port.Notifier;
import io.zmbackup.core.port.RunLock;
import io.zmbackup.core.port.ServerConfigArchiver;
import io.zmbackup.core.port.StorageProvider;
import io.zmbackup.core.port.ZimbraLdapExporter;
import io.zmbackup.core.port.ZimbraMailboxExporter;
import io.zmbackup.core.service.BackupService;
import io.zmbackup.core.service.HousekeepService;
import io.zmbackup.core.service.MigrationService;
import io.zmbackup.core.service.RestoreService;
import io.zmbackup.core.service.SessionService;
import io.zmbackup.local.EmailNotifier;
import io.zmbackup.local.FileBlocklist;
import io.zmbackup.local.LocalStorageProvider;
import io.zmbackup.local.ServerConfigFileArchiver;
import io.zmbackup.local.SqliteMetadataStore;
import io.zmbackup.zimbra.MailboxTransferSettings;
import io.zmbackup.zimbra.UnboundIdLdapAdapter;
import io.zmbackup.zimbra.ZimbraRestMailboxExporter;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.FileAppender;
import ch.qos.logback.core.encoder.LayoutWrappingEncoder;
import java.io.Closeable;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.slf4j.LoggerFactory;
import org.slf4j.bridge.SLF4JBridgeHandler;

/**
 * Builds every part from the config, with plain constructors instead of a dependency injection framework. A
 * new one is built for each command.
 */
public final class AppContext {

    private static final String METADATA_STORE_FILENAME = "sessions.sqlite3";

    private static final Duration DYNAMODB_LOCK_LEASE = Duration.ofHours(24);

    public static final List<String> ALL_LOCK_RESOURCES =
            Arrays.stream(BackupType.values()).map(BackupType::sessionPrefix).toList();

    private static final Notifier NO_NOTIFIER = new Notifier() {
        @Override
        public void notifyBegin(String sessionId, BackupType type) {}

        @Override
        public void notifyFinish(
                String sessionId,
                BackupType type,
                SessionStatus status,
                String size,
                int accountCount,
                EmptyMailboxReport emptyMailboxes) {}
    };

    private static final String ROOT_LOGGER_NAME = "io.zmbackup";

    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(AppContext.class);

    private final AppConfig config;
    private final StorageProvider storageProvider;
    private final MetadataStore metadataStore;
    private final AccountDiscovery accountDiscovery;
    private final ZimbraLdapExporter ldapExporter;
    private final ZimbraMailboxExporter mailboxExporter;
    private final SessionService sessionService;
    private final BackupService backupService;
    private final RestoreService restoreService;
    private final HousekeepService housekeepService;
    private final MigrationService migrationService;

    public AppContext(AppConfig config) throws IOException {
        checkBackupUser(config);
        this.config = config;
        installLogging(config.backup().logFile());
        checkInsecureSettings(config);
        checkAdminCredentialTemplating(config);
        this.storageProvider = buildStorageProvider(config);
        MetadataStore builtMetadataStore = buildMetadataStore(config);
        this.metadataStore = builtMetadataStore;
        try {
            UnboundIdLdapAdapter ldapAdapter = new UnboundIdLdapAdapter(
                    config.zimbraLdap().url(),
                    config.zimbraLdap().bindDn(),
                    config.zimbraLdap().bindPassword(),
                    config.zimbraLdap().sslEnabled(),
                    config.zimbraLdap().caCertificatePath(),
                    config.zimbraLdap().trustAllCertificates(),
                    config.zimbraMailbox().backupInactiveAccounts(),
                    config.zimbraLdap().responseTimeoutSeconds() * 1000L);
            this.accountDiscovery = ldapAdapter;
            this.ldapExporter = ldapAdapter;
            this.mailboxExporter = new ZimbraRestMailboxExporter(
                    config.zimbraMailbox().restBaseUrl(),
                    config.zimbraMailbox().adminUser(),
                    config.zimbraMailbox().adminPassword(),
                    config.zimbraMailbox().caCertificatePath(),
                    config.zimbraMailbox().trustAllCertificates(),
                    transferSettings(config));
            Blocklist blocklist = new FileBlocklist(config.backup().blockedListFile());
            Notifier notifier = emailNotifier(config);
            ServerConfigArchiver serverConfigArchiver = new ServerConfigFileArchiver(
                    config.serverConfig().paths().stream().map(Path::of).toList());
            this.sessionService = new SessionService(storageProvider, metadataStore);
            this.backupService = BackupService.builder(
                            accountDiscovery, ldapExporter, mailboxExporter, storageProvider, metadataStore)
                    .blocklist(blocklist)
                    .notifier(notifier)
                    .serverConfigArchiver(serverConfigArchiver)
                    .maxParallelProcesses(config.backup().maxParallelProcesses())
                    .lockBackup(config.backup().lockBackup())
                    .build();
            this.restoreService = new RestoreService(
                    ldapExporter,
                    mailboxExporter,
                    storageProvider,
                    metadataStore,
                    config.backup().maxParallelProcesses(),
                    serverConfigArchiver);
            this.housekeepService = new HousekeepService(storageProvider, metadataStore);
            this.migrationService = new MigrationService(storageProvider, metadataStore);
        } catch (IOException | RuntimeException e) {
            // The caller never gets this object, so nobody else could close the database.
            closeIfCloseable(builtMetadataStore);
            throw e;
        }
    }

    private static void closeIfCloseable(MetadataStore metadataStore) throws IOException {
        if (metadataStore instanceof Closeable closeable) {
            closeable.close();
        }
    }

    private static StorageProvider buildStorageProvider(AppConfig config) {
        if (config.storage().backend() == StorageBackend.S3) {
            S3Config s3 = config.storage().s3();
            return new S3StorageProvider(s3.bucket(), s3.region(), s3.prefix(), s3.endpointOverride());
        }
        return new LocalStorageProvider(config.backup().workDir());
    }

    private static MetadataStore buildMetadataStore(AppConfig config) throws IOException {
        if (config.metadata().backend() == MetadataBackend.DYNAMODB) {
            DynamoDbConfig dynamodb = config.metadata().dynamodb();
            return new DynamoDBMetadataStore(
                    dynamodb.region(), dynamodb.sessionTable(), dynamodb.accountTable(), dynamodb.endpointOverride());
        }
        checkForStrandedMetadataStore(config);
        return new SqliteMetadataStore(config.backup().metadataDir().resolve(METADATA_STORE_FILENAME));
    }

    private static void checkForStrandedMetadataStore(AppConfig config) {
        Path workDir = config.backup().workDir().toAbsolutePath().normalize();
        Path metadataDir = config.backup().metadataDir().toAbsolutePath().normalize();
        if (workDir.equals(metadataDir)) {
            return;
        }
        Path stranded = workDir.resolve(METADATA_STORE_FILENAME);
        if (!Files.exists(stranded)) {
            return;
        }
        Path active = metadataDir.resolve(METADATA_STORE_FILENAME);
        if (!Files.exists(active)) {
            throw new ConfigException("backup.metadataDir is " + metadataDir + " but the session database is still at "
                    + stranded + ". Starting would create an empty database there, and the backups recorded in "
                    + stranded + " would never be listed, restored or rotated by housekeep. Move " + stranded
                    + " to " + metadataDir + " before running zmbackup again.");
        }
        LOG.warn("Found a second session database at {} while backup.metadataDir is {}. The backups recorded in {}"
                        + " are not listed, restored or rotated by housekeep, and their files stay in {} until they are"
                        + " deleted by hand.",
                stranded,
                metadataDir,
                stranded,
                workDir);
    }

    public static RunLock acquireRunLock(AppConfig config) throws IOException {
        return acquireRunLock(config, ALL_LOCK_RESOURCES);
    }

    /**
     * Follows the metadata backend, not the storage backend: the records are what identifies an install.
     * Static, because the lock must be held before an AppContext is built.
     */
    public static RunLock acquireRunLock(AppConfig config, List<String> lockResources) throws IOException {
        if (config.metadata().backend() == MetadataBackend.DYNAMODB) {
            DynamoDbConfig dynamodb = config.metadata().dynamodb();
            return DynamoDBLock.acquire(
                    dynamodb.region(),
                    dynamodb.lockTable(),
                    dynamodb.endpointOverride(),
                    DYNAMODB_LOCK_LEASE,
                    lockResources);
        }
        return PidLock.acquireForResources(config.backup().metadataDir(), lockResources);
    }

    private static void checkBackupUser(AppConfig config) {
        String expected = config.zimbraMailbox().backupUser();
        String actual = System.getProperty("user.name");
        if (!expected.equals(actual)) {
            throw new PrivilegeException("You need to be " + expected + " to run this software.");
        }
    }

    private static void checkInsecureSettings(AppConfig config) {
        if (!config.zimbraLdap().sslEnabled()) {
            refuseUnlessAllowInsecure(
                    config,
                    "zimbraLdap.sslEnabled is false: the LDAP admin bind will not use StartTLS and its"
                            + " credentials will be sent in cleartext. The bash tool never allowed this.");
        } else if (config.zimbraLdap().caCertificatePath() == null && config.zimbraLdap().trustAllCertificates()) {
            refuseUnlessAllowInsecure(
                    config,
                    "zimbraLdap.trustAllCertificates is true: the LDAP StartTLS connection will accept any"
                            + " server certificate, which does not protect against an active MITM attack."
                            + " Configure zimbraLdap.caCertificatePath instead for production use.");
        }
        if (!config.zimbraMailbox().restBaseUrl().toLowerCase(Locale.ROOT).startsWith("https://")) {
            refuseUnlessAllowInsecure(
                    config,
                    "zimbraMailbox.restBaseUrl does not start with https://: mailbox REST requests,"
                            + " including the admin Basic-auth credentials, will be sent in cleartext."
                            + " Configure an https:// URL for production use.");
        } else if (config.zimbraMailbox().caCertificatePath() == null
                && config.zimbraMailbox().trustAllCertificates()) {
            refuseUnlessAllowInsecure(
                    config,
                    "zimbraMailbox.trustAllCertificates is true: the mailbox REST connection will accept any"
                            + " server certificate, which does not protect against an active MITM attack."
                            + " Configure zimbraMailbox.caCertificatePath instead for production use.");
        }
        if (config.storage().backend() == StorageBackend.S3
                && !isHttpsOrUnset(config.storage().s3().endpointOverride())) {
            refuseUnlessAllowInsecure(
                    config,
                    "storage.s3.endpointOverride does not use https://: S3 requests will be sent in cleartext."
                            + " Configure an https:// endpoint for production use.");
        }
        if (config.metadata().backend() == MetadataBackend.DYNAMODB
                && !isHttpsOrUnset(config.metadata().dynamodb().endpointOverride())) {
            refuseUnlessAllowInsecure(
                    config,
                    "metadata.dynamodb.endpointOverride does not use https://: DynamoDB requests will be sent in"
                            + " cleartext. Configure an https:// endpoint for production use.");
        }
    }

    /** Only warns: equal values are probably a mistake, but not certainly. */
    private static void checkAdminCredentialTemplating(AppConfig config) {
        if (config.zimbraMailbox().adminUser().equals(config.zimbraMailbox().backupUser())) {
            LOG.warn(
                    "zimbraMailbox.adminUser ('{}') is the same value as zimbraMailbox.backupUser: this is the"
                            + " exact pre-#407 mistemplating bug (adminUser wrongly templated from the OS service"
                            + " account instead of a real Zimbra admin address) and every mailbox export/restore"
                            + " will fail with a REST 401. Set zimbraMailbox.adminUser to a real admin@<domain>"
                            + " account if this was not intentional.",
                    config.zimbraMailbox().adminUser());
        }
        if (config.zimbraMailbox().adminPassword().equals(config.zimbraLdap().bindPassword())) {
            LOG.warn(
                    "zimbraMailbox.adminPassword is the same value as zimbraLdap.bindPassword: this is the exact"
                            + " pre-#407 mistemplating bug (adminPassword wrongly templated from the LDAP bind"
                            + " password) and every mailbox export/restore will fail with a REST 401. Set"
                            + " zimbraMailbox.adminPassword to the real Zimbra admin account's own password if"
                            + " this was not intentional.");
        }
    }

    private static boolean isHttpsOrUnset(URI endpointOverride) {
        return endpointOverride == null
                || "https".equalsIgnoreCase(endpointOverride.getScheme());
    }

    private static void refuseUnlessAllowInsecure(AppConfig config, String message) {
        if (!config.allowInsecure()) {
            throw new ConfigException(message + " Set allowInsecure: true in zmbackup.yaml to run anyway.");
        }
        LOG.warn(message);
    }

    private static void installLogging(Path logFile) {
        SLF4JBridgeHandler.removeHandlersForRootLogger();
        SLF4JBridgeHandler.install();

        LoggerContext loggerContext = (LoggerContext) LoggerFactory.getILoggerFactory();
        Logger zmbackupLogger = loggerContext.getLogger(ROOT_LOGGER_NAME);
        zmbackupLogger.setAdditive(false);
        zmbackupLogger.setLevel(Level.INFO);
        zmbackupLogger.detachAndStopAllAppenders();
        zmbackupLogger.addAppender(fileAppender(logFile, loggerContext));
        zmbackupLogger.addAppender(syslogAppender(loggerContext));
    }

    private static FileAppender<ILoggingEvent> fileAppender(Path logFile, LoggerContext loggerContext) {
        LayoutWrappingEncoder<ILoggingEvent> encoder = new LayoutWrappingEncoder<>();
        encoder.setContext(loggerContext);
        encoder.setLayout(new ZmlogLayout());
        encoder.start();

        FileAppender<ILoggingEvent> appender = new FileAppender<>();
        appender.setContext(loggerContext);
        appender.setName("zmbackup-logfile");
        appender.setFile(logFile.toString());
        appender.setAppend(true);
        appender.setEncoder(encoder);
        appender.start();
        return appender;
    }

    private static LocalSyslogAppender syslogAppender(LoggerContext loggerContext) {
        LocalSyslogAppender appender = new LocalSyslogAppender();
        appender.setContext(loggerContext);
        appender.setName("zmbackup-syslog");
        appender.start();
        return appender;
    }

    static final String EXPORT_JOURNAL_DIR_NAME = "mailbox-export-journal";

    static MailboxTransferSettings transferSettings(AppConfig config) {
        ZimbraMailboxConfig mailbox = config.zimbraMailbox();
        Path journalDir = mailbox.exportJournalDir() != null
                ? mailbox.exportJournalDir()
                : config.backup().metadataDir().resolve(EXPORT_JOURNAL_DIR_NAME);
        return new MailboxTransferSettings(
                Duration.ofSeconds(mailbox.exportHeaderTimeoutSeconds()),
                Duration.ofSeconds(mailbox.exportInactivityTimeoutSeconds()),
                Duration.ofSeconds(mailbox.restoreTimeoutSeconds()),
                mailbox.batchedExport(),
                mailbox.batchedRestore(),
                journalDir,
                mailbox.transferRetries(),
                MailboxTransferSettings.DEFAULT_RETRY_BACKOFF,
                MailboxTransferSettings.DEFAULT_JOURNAL_MAX_AGE);
    }

    private static Notifier emailNotifier(AppConfig config) {
        EmailNotifyLevel level = config.backup().emailNotify().level();
        if (level == EmailNotifyLevel.NONE) {
            return NO_NOTIFIER;
        }
        boolean notifyOnBegin = level == EmailNotifyLevel.ALL || level == EmailNotifyLevel.START;
        boolean notifyOnFinishSuccess = level == EmailNotifyLevel.ALL || level == EmailNotifyLevel.FINISH;
        boolean notifyOnFinishError = level == EmailNotifyLevel.ALL || level == EmailNotifyLevel.ERROR;
        return new EmailNotifier(
                config.backup().emailNotify().smtpHost(),
                config.backup().emailNotify().smtpPort(),
                config.backup().emailNotify().sender(),
                config.backup().emailNotify().recipient(),
                notifyOnBegin,
                notifyOnFinishSuccess,
                notifyOnFinishError);
    }

    public static AppContext fromConfigFile(Path configFile) throws IOException {
        return new AppContext(YamlConfigLoader.load(configFile));
    }

    public AppConfig config() {
        return config;
    }

    public StorageProvider storageProvider() {
        return storageProvider;
    }

    public MetadataStore metadataStore() {
        return metadataStore;
    }

    public AccountDiscovery accountDiscovery() {
        return accountDiscovery;
    }

    public ZimbraMailboxExporter mailboxExporter() {
        return mailboxExporter;
    }

    public SessionService sessionService() {
        return sessionService;
    }

    public BackupService backupService() {
        return backupService;
    }

    public RestoreService restoreService() {
        return restoreService;
    }

    public HousekeepService housekeepService() {
        return housekeepService;
    }

    public MigrationService migrationService() {
        return migrationService;
    }
}
