package io.zmbackup.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import io.zmbackup.app.config.AppConfig;
import io.zmbackup.app.config.BackupConfig;
import io.zmbackup.app.config.ConfigException;
import io.zmbackup.app.config.DynamoDbConfig;
import io.zmbackup.app.config.EmailNotifyConfig;
import io.zmbackup.app.config.EmailNotifyLevel;
import io.zmbackup.app.config.MetadataBackend;
import io.zmbackup.app.config.MetadataConfig;
import io.zmbackup.app.config.S3Config;
import io.zmbackup.app.config.ServerConfigConfig;
import io.zmbackup.app.config.StorageBackend;
import io.zmbackup.app.config.StorageConfig;
import io.zmbackup.app.config.ZimbraLdapConfig;
import io.zmbackup.app.config.ZimbraMailboxConfig;
import io.zmbackup.aws.DynamoDBLock;
import io.zmbackup.aws.DynamoDBMetadataStore;
import io.zmbackup.aws.S3StorageProvider;
import io.zmbackup.core.port.RunLock;
import io.zmbackup.local.LocalStorageProvider;
import io.zmbackup.local.SqliteMetadataStore;
import io.zmbackup.zimbra.MailboxTransferSettings;
import io.zmbackup.zimbra.UnboundIdLdapAdapter;
import io.zmbackup.zimbra.ZimbraRestMailboxExporter;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

class AppContextTest {

    private static final StorageConfig LOCAL_STORAGE = new StorageConfig(StorageBackend.LOCAL, null);

    private static final MetadataConfig SQLITE_METADATA = new MetadataConfig(MetadataBackend.SQLITE, null);

    private static final ServerConfigConfig DEFAULT_SERVER_CONFIG =
            new ServerConfigConfig(ServerConfigConfig.DEFAULT_PATHS);

    @BeforeAll
    static void setUpCredentials() {
        System.setProperty("aws.accessKeyId", "test");
        System.setProperty("aws.secretAccessKey", "test");
    }

    @TempDir
    Path tempDir;

    @Test
    void wiresComponentsFromConfig() throws IOException {
        AppConfig config = configWithWorkDir(tempDir);

        AppContext context = new AppContext(config);

        assertEquals(config, context.config());
        assertInstanceOf(LocalStorageProvider.class, context.storageProvider());
        assertInstanceOf(SqliteMetadataStore.class, context.metadataStore());
        assertInstanceOf(UnboundIdLdapAdapter.class, context.accountDiscovery());
        assertInstanceOf(ZimbraRestMailboxExporter.class, context.mailboxExporter());
        assertTrue(Files.exists(tempDir.resolve("sessions.sqlite3")));
    }

    @Test
    void wiresComponentsWithSeparateMetadataDirPlacesDatabaseAndLockThereInsteadOfWorkDir() throws Exception {
        Path workDir = tempDir.resolve("workdir");
        Path metadataDir = tempDir.resolve("metadatadir");
        Files.createDirectories(workDir);
        AppConfig config = configWithWorkDirAndMetadataDir(workDir, metadataDir);

        try (RunLock lock = AppContext.acquireRunLock(config)) {
            new AppContext(config);

            assertTrue(Files.exists(metadataDir.resolve("sessions.sqlite3")));
            assertFalse(Files.exists(workDir.resolve("sessions.sqlite3")));
            assertTrue(Files.exists(metadataDir.resolve("zmbackup-full.pid")));
            assertFalse(Files.exists(workDir.resolve("zmbackup-full.pid")));
        }
    }

    @Test
    void refusesToStartWhenMetadataDirIsSetButTheDatabaseIsStillInWorkDir() throws IOException {
        Path workDir = tempDir.resolve("workdir");
        Path metadataDir = tempDir.resolve("metadatadir");
        Files.createDirectories(workDir);
        Files.writeString(workDir.resolve("sessions.sqlite3"), "existing");
        AppConfig config = configWithWorkDirAndMetadataDir(workDir, metadataDir);

        ConfigException exception = assertThrows(ConfigException.class, () -> new AppContext(config));

        assertTrue(exception.getMessage().contains(workDir.resolve("sessions.sqlite3").toString()));
        assertTrue(exception.getMessage().contains("housekeep"));
        assertFalse(Files.exists(metadataDir.resolve("sessions.sqlite3")));
    }

    @Test
    void warnsWhenBothWorkDirAndMetadataDirHoldASessionDatabase() throws IOException {
        Path workDir = tempDir.resolve("workdir");
        Path metadataDir = tempDir.resolve("metadatadir");
        Files.createDirectories(workDir);
        Files.createDirectories(metadataDir);
        new SqliteMetadataStore(workDir.resolve("sessions.sqlite3")).close();
        new SqliteMetadataStore(metadataDir.resolve("sessions.sqlite3")).close();
        AppConfig config = configWithWorkDirAndMetadataDir(workDir, metadataDir);

        List<String> warnings = captureAppContextWarnings(() -> new AppContext(config));

        assertTrue(warnings.stream().anyMatch(message -> message.contains(workDir.resolve("sessions.sqlite3").toString())
                && message.contains("housekeep")));
    }

    @Test
    void doesNotCheckForAStrandedDatabaseWhenMetadataDirIsWorkDir() throws IOException {
        new SqliteMetadataStore(tempDir.resolve("sessions.sqlite3")).close();
        AppConfig config = configWithWorkDirAndMetadataDir(tempDir, tempDir.resolve("."));

        List<String> warnings = captureAppContextWarnings(() -> new AppContext(config));

        assertTrue(warnings.stream().noneMatch(message -> message.contains("second session database")));
    }

    @Test
    void fromConfigFileLoadsAndWiresComponents() throws IOException {
        Path configFile = tempDir.resolve("zmbackup.yaml");
        Files.writeString(
                configFile,
                """
                zimbraLdap:
                  url: ldap://127.0.0.1:389
                  bindDn: uid=zimbra,cn=admins,cn=zimbra
                  bindPassword: secret
                zimbraMailbox:
                  backupUser: %s
                  restBaseUrl: https://127.0.0.1:7071
                  adminUser: zimbra
                  adminPassword: secret
                backup:
                  workDir: %s
                  logFile: %s
                  blockedListFile: %s
                  emailNotify:
                    recipient: admin@example.com
                    sender: root@example.com
                """
                        .formatted(
                                System.getProperty("user.name"),
                                tempDir,
                                tempDir.resolve("zmbackup.log"),
                                tempDir.resolve("blockedlist.conf")));

        AppContext context = AppContext.fromConfigFile(configFile);

        assertEquals("ldap://127.0.0.1:389", context.config().zimbraLdap().url());
        assertTrue(Files.exists(tempDir.resolve("sessions.sqlite3")));
    }

    @Test
    void wiresComponentsWhenEmailNotifyLevelIsNoneWithNoRecipientOrSender() throws IOException {
        AppConfig config = new AppConfig(
                new ZimbraLdapConfig(
                        "ldap://127.0.0.1:389", "uid=zimbra,cn=admins,cn=zimbra", "secret", true, null, false, 600),
                new ZimbraMailboxConfig(
                        System.getProperty("user.name"),
                        true,
                        "https://127.0.0.1:7071",
                        "zimbra",
                        "secret",
                        null,
                        false),
                new BackupConfig(
                        tempDir,
                        tempDir,
                        tempDir.resolve("zmbackup.log"),
                        tempDir.resolve("blockedlist.conf"),
                        3,
                        30,
                        0,
                        true,
                        false,
                        new EmailNotifyConfig(
                                EmailNotifyLevel.NONE,
                                null,
                                null,
                                EmailNotifyConfig.DEFAULT_SMTP_HOST,
                                EmailNotifyConfig.DEFAULT_SMTP_PORT)),
                LOCAL_STORAGE,
                SQLITE_METADATA,
                DEFAULT_SERVER_CONFIG,
                false);

        AppContext context = new AppContext(config);

        assertEquals(config, context.config());
    }

    @Test
    void constructorRejectsMismatchedBackupUser() {
        AppConfig config = configWithWorkDir(tempDir, "not-the-real-user");

        PrivilegeException exception = assertThrows(PrivilegeException.class, () -> new AppContext(config));

        assertEquals("You need to be not-the-real-user to run this software.", exception.getMessage());
    }

    @Test
    void constructorRefusesInsecureLdapSslWithoutAllowInsecure() {
        AppConfig config = configWithSslEnabled(tempDir, false, false);

        ConfigException exception = assertThrows(ConfigException.class, () -> new AppContext(config));

        assertTrue(exception.getMessage().startsWith("zimbraLdap.sslEnabled is false"));
    }

    @Test
    void constructorAllowsInsecureLdapSslWhenAllowInsecureIsSet() throws IOException {
        AppConfig config = configWithSslEnabled(tempDir, false, true);

        AppContext context = new AppContext(config);

        assertEquals(config, context.config());
    }

    @Test
    void constructorRefusesMailboxTrustAllCertificatesWithoutAllowInsecure() {
        AppConfig config = configWithMailboxTrustAllCertificates(tempDir, false);

        ConfigException exception = assertThrows(ConfigException.class, () -> new AppContext(config));

        assertTrue(exception.getMessage().startsWith("zimbraMailbox.trustAllCertificates is true"));
    }

    @Test
    void constructorAllowsMailboxTrustAllCertificatesWhenAllowInsecureIsSet() throws IOException {
        AppConfig config = configWithMailboxTrustAllCertificates(tempDir, true);

        AppContext context = new AppContext(config);

        assertEquals(config, context.config());
    }

    @Test
    void wiresS3StorageProviderAndDynamoDBLockWhenCloudBackendsAreConfigured() throws Exception {
        WireMockServer wireMockServer = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        wireMockServer.start();
        try {
            wireMockServer.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post(
                            com.github.tomakehurst.wiremock.client.WireMock.anyUrl())
                    .withHeader(
                            "X-Amz-Target",
                            com.github.tomakehurst.wiremock.client.WireMock.equalTo("DynamoDB_20120810.PutItem"))
                    .willReturn(com.github.tomakehurst.wiremock.client.WireMock.aResponse().withStatus(200)));
            wireMockServer.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post(
                            com.github.tomakehurst.wiremock.client.WireMock.anyUrl())
                    .withHeader(
                            "X-Amz-Target",
                            com.github.tomakehurst.wiremock.client.WireMock.equalTo("DynamoDB_20120810.DeleteItem"))
                    .willReturn(com.github.tomakehurst.wiremock.client.WireMock.aResponse().withStatus(200)));
            AppConfig config = configWithCloudBackends(tempDir, URI.create(wireMockServer.baseUrl()), true);

            AppContext context = new AppContext(config);

            assertInstanceOf(S3StorageProvider.class, context.storageProvider());
            assertInstanceOf(DynamoDBMetadataStore.class, context.metadataStore());
            try (RunLock lock = AppContext.acquireRunLock(config)) {
                assertInstanceOf(DynamoDBLock.class, lock);
            }
        } finally {
            wireMockServer.stop();
        }
    }

    @Test
    void constructorRefusesInsecureS3EndpointOverrideWithoutAllowInsecure() {
        AppConfig config = configWithCloudBackends(tempDir, URI.create("http://127.0.0.1:1"), false);

        ConfigException exception = assertThrows(ConfigException.class, () -> new AppContext(config));

        assertTrue(exception.getMessage().startsWith("storage.s3.endpointOverride"));
    }

    @Test
    void warnsWhenAdminUserIsTheSameValueAsBackupUser() throws IOException {
        AppConfig config = configWithAdminCredentials(tempDir, System.getProperty("user.name"), "different-secret");
        List<String> warnings = captureAppContextWarnings(() -> new AppContext(config));

        assertTrue(warnings.stream().anyMatch(message -> message.contains("zimbraMailbox.adminUser")
                && message.contains("zimbraMailbox.backupUser")));
    }

    @Test
    void warnsWhenAdminPasswordIsTheSameValueAsLdapBindPassword() throws IOException {
        AppConfig config = configWithAdminCredentials(tempDir, "zimbra", "secret");
        List<String> warnings = captureAppContextWarnings(() -> new AppContext(config));

        assertTrue(warnings.stream().anyMatch(message -> message.contains("zimbraMailbox.adminPassword")
                && message.contains("zimbraLdap.bindPassword")));
    }

    @Test
    void doesNotWarnWhenAdminCredentialsDifferFromBackupUserAndBindPassword() throws IOException {
        AppConfig config = configWithAdminCredentials(tempDir, "zimbra", "different-secret");
        List<String> warnings = captureAppContextWarnings(() -> new AppContext(config));

        assertTrue(warnings.stream().noneMatch(message -> message.contains("mistemplating")));
    }

    private interface ThrowingRunnable {
        void run() throws IOException;
    }

    private static List<String> captureAppContextWarnings(ThrowingRunnable action) throws IOException {
        List<String> messages = new ArrayList<>();
        AppenderBase<ILoggingEvent> appender = new AppenderBase<>() {
            @Override
            protected void append(ILoggingEvent event) {
                messages.add(event.getFormattedMessage());
            }
        };
        appender.start();
        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(AppContext.class);
        logger.addAppender(appender);
        try {
            action.run();
        } finally {
            logger.detachAppender(appender);
        }
        return messages;
    }

    private static AppConfig configWithAdminCredentials(Path workDir, String adminUser, String adminPassword) {
        return new AppConfig(
                new ZimbraLdapConfig(
                        "ldap://127.0.0.1:389", "uid=zimbra,cn=admins,cn=zimbra", "secret", true, null, false, 600),
                new ZimbraMailboxConfig(
                        System.getProperty("user.name"),
                        true,
                        "https://127.0.0.1:7071",
                        adminUser,
                        adminPassword,
                        null,
                        false),
                new BackupConfig(
                        workDir,
                        workDir,
                        workDir.resolve("zmbackup.log"),
                        workDir.resolve("blockedlist.conf"),
                        3,
                        30,
                        0,
                        true,
                        false,
                        new EmailNotifyConfig(
                                EmailNotifyLevel.ALL,
                                "admin@example.com",
                                "root@example.com",
                                EmailNotifyConfig.DEFAULT_SMTP_HOST,
                                EmailNotifyConfig.DEFAULT_SMTP_PORT)),
                LOCAL_STORAGE,
                SQLITE_METADATA,
                DEFAULT_SERVER_CONFIG,
                false);
    }

    private static AppConfig configWithCloudBackends(Path workDir, URI endpointOverride, boolean allowInsecure) {
        return new AppConfig(
                new ZimbraLdapConfig(
                        "ldap://127.0.0.1:389", "uid=zimbra,cn=admins,cn=zimbra", "secret", true, null, false, 600),
                new ZimbraMailboxConfig(
                        System.getProperty("user.name"),
                        true,
                        "https://127.0.0.1:7071",
                        "zimbra",
                        "secret",
                        null,
                        false),
                new BackupConfig(
                        workDir,
                        workDir,
                        workDir.resolve("zmbackup.log"),
                        workDir.resolve("blockedlist.conf"),
                        3,
                        30,
                        0,
                        true,
                        false,
                        new EmailNotifyConfig(
                                EmailNotifyLevel.ALL,
                                "admin@example.com",
                                "root@example.com",
                                EmailNotifyConfig.DEFAULT_SMTP_HOST,
                                EmailNotifyConfig.DEFAULT_SMTP_PORT)),
                new StorageConfig(
                        StorageBackend.S3,
                        new S3Config("test-bucket", "us-east-1", S3Config.DEFAULT_PREFIX, endpointOverride)),
                new MetadataConfig(
                        MetadataBackend.DYNAMODB,
                        new DynamoDbConfig(
                                "us-east-1",
                                DynamoDbConfig.DEFAULT_SESSION_TABLE,
                                DynamoDbConfig.DEFAULT_ACCOUNT_TABLE,
                                DynamoDbConfig.DEFAULT_LOCK_TABLE,
                                endpointOverride)),
                DEFAULT_SERVER_CONFIG,
                allowInsecure);
    }

    @Test
    void exportJournalDefaultsToAFolderInTheMetadataDir() {
        Path workDir = tempDir.resolve("work");
        Path metadataDir = tempDir.resolve("meta");

        MailboxTransferSettings settings =
                AppContext.transferSettings(configWithWorkDirAndMetadataDir(workDir, metadataDir));

        assertEquals(metadataDir.resolve("mailbox-export-journal"), settings.exportJournalDir());
        assertEquals(Duration.ofMinutes(5), settings.exportHeaderTimeout());
        assertEquals(Duration.ofMinutes(10), settings.exportInactivityTimeout());
        assertEquals(Duration.ofHours(24), settings.restoreTimeout());
        assertTrue(settings.batchedExport());
        assertTrue(settings.batchedRestore());
        assertEquals(3, settings.retries());
    }

    private static AppConfig configWithWorkDir(Path workDir) {
        return configWithWorkDir(workDir, System.getProperty("user.name"));
    }

    private static AppConfig configWithWorkDirAndMetadataDir(Path workDir, Path metadataDir) {
        return new AppConfig(
                new ZimbraLdapConfig(
                        "ldap://127.0.0.1:389", "uid=zimbra,cn=admins,cn=zimbra", "secret", true, null, false, 600),
                new ZimbraMailboxConfig(
                        System.getProperty("user.name"),
                        true,
                        "https://127.0.0.1:7071",
                        "zimbra",
                        "secret",
                        null,
                        false),
                new BackupConfig(
                        workDir,
                        metadataDir,
                        workDir.resolve("zmbackup.log"),
                        workDir.resolve("blockedlist.conf"),
                        3,
                        30,
                        0,
                        true,
                        false,
                        new EmailNotifyConfig(
                                EmailNotifyLevel.ALL,
                                "admin@example.com",
                                "root@example.com",
                                EmailNotifyConfig.DEFAULT_SMTP_HOST,
                                EmailNotifyConfig.DEFAULT_SMTP_PORT)),
                LOCAL_STORAGE,
                SQLITE_METADATA,
                DEFAULT_SERVER_CONFIG,
                false);
    }

    private static AppConfig configWithWorkDir(Path workDir, String backupUser) {
        return new AppConfig(
                new ZimbraLdapConfig(
                        "ldap://127.0.0.1:389", "uid=zimbra,cn=admins,cn=zimbra", "secret", true, null, false, 600),
                new ZimbraMailboxConfig(backupUser, true, "https://127.0.0.1:7071", "zimbra", "secret", null, false),
                new BackupConfig(
                        workDir,
                        workDir,
                        workDir.resolve("zmbackup.log"),
                        workDir.resolve("blockedlist.conf"),
                        3,
                        30,
                        0,
                        true,
                        false,
                        new EmailNotifyConfig(
                                EmailNotifyLevel.ALL,
                                "admin@example.com",
                                "root@example.com",
                                EmailNotifyConfig.DEFAULT_SMTP_HOST,
                                EmailNotifyConfig.DEFAULT_SMTP_PORT)),
                LOCAL_STORAGE,
                SQLITE_METADATA,
                DEFAULT_SERVER_CONFIG,
                false);
    }

    private static AppConfig configWithSslEnabled(Path workDir, boolean sslEnabled, boolean allowInsecure) {
        return new AppConfig(
                new ZimbraLdapConfig(
                        "ldap://127.0.0.1:389",
                        "uid=zimbra,cn=admins,cn=zimbra",
                        "secret",
                        sslEnabled,
                        null,
                        false,
                        600),
                new ZimbraMailboxConfig(
                        System.getProperty("user.name"),
                        true,
                        "https://127.0.0.1:7071",
                        "zimbra",
                        "secret",
                        null,
                        false),
                new BackupConfig(
                        workDir,
                        workDir,
                        workDir.resolve("zmbackup.log"),
                        workDir.resolve("blockedlist.conf"),
                        3,
                        30,
                        0,
                        true,
                        false,
                        new EmailNotifyConfig(
                                EmailNotifyLevel.ALL,
                                "admin@example.com",
                                "root@example.com",
                                EmailNotifyConfig.DEFAULT_SMTP_HOST,
                                EmailNotifyConfig.DEFAULT_SMTP_PORT)),
                LOCAL_STORAGE,
                SQLITE_METADATA,
                DEFAULT_SERVER_CONFIG,
                allowInsecure);
    }

    private static AppConfig configWithMailboxTrustAllCertificates(Path workDir, boolean allowInsecure) {
        return new AppConfig(
                new ZimbraLdapConfig(
                        "ldap://127.0.0.1:389", "uid=zimbra,cn=admins,cn=zimbra", "secret", true, null, false, 600),
                new ZimbraMailboxConfig(
                        System.getProperty("user.name"),
                        true,
                        "https://127.0.0.1:7071",
                        "zimbra",
                        "secret",
                        null,
                        true),
                new BackupConfig(
                        workDir,
                        workDir,
                        workDir.resolve("zmbackup.log"),
                        workDir.resolve("blockedlist.conf"),
                        3,
                        30,
                        0,
                        true,
                        false,
                        new EmailNotifyConfig(
                                EmailNotifyLevel.ALL,
                                "admin@example.com",
                                "root@example.com",
                                EmailNotifyConfig.DEFAULT_SMTP_HOST,
                                EmailNotifyConfig.DEFAULT_SMTP_PORT)),
                LOCAL_STORAGE,
                SQLITE_METADATA,
                DEFAULT_SERVER_CONFIG,
                allowInsecure);
    }
}
