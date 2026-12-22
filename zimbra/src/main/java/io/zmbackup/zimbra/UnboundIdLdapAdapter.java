package io.zmbackup.zimbra;

import com.unboundid.ldap.sdk.BindRequest;
import com.unboundid.ldap.sdk.Entry;
import com.unboundid.ldap.sdk.ExtendedResult;
import com.unboundid.ldap.sdk.Filter;
import com.unboundid.ldap.sdk.LDAPConnection;
import com.unboundid.ldap.sdk.LDAPConnectionOptions;
import com.unboundid.ldap.sdk.LDAPConnectionPool;
import com.unboundid.ldap.sdk.LDAPConnectionPoolStatistics;
import com.unboundid.ldap.sdk.LDAPException;
import com.unboundid.ldap.sdk.LDAPURL;
import com.unboundid.ldap.sdk.PostConnectProcessor;
import com.unboundid.ldap.sdk.ResultCode;
import com.unboundid.ldap.sdk.SearchRequest;
import com.unboundid.ldap.sdk.SearchResult;
import com.unboundid.ldap.sdk.SearchResultEntry;
import com.unboundid.ldap.sdk.SearchScope;
import com.unboundid.ldap.sdk.ServerSet;
import com.unboundid.ldap.sdk.SimpleBindRequest;
import com.unboundid.ldap.sdk.SingleServerSet;
import com.unboundid.ldap.sdk.StartTLSPostConnectProcessor;
import com.unboundid.ldap.sdk.extensions.StartTLSExtendedRequest;
import com.unboundid.ldif.LDIFException;
import com.unboundid.ldif.LDIFReader;
import com.unboundid.ldif.LDIFWriter;
import com.unboundid.util.ssl.SSLUtil;
import com.unboundid.util.ssl.TrustAllTrustManager;
import io.zmbackup.core.domain.Identifiers;
import io.zmbackup.core.domain.LdapObjectType;
import io.zmbackup.core.port.AccountDiscovery;
import io.zmbackup.core.port.ZimbraLdapExporter;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.GeneralSecurityException;
import java.security.cert.CertificateException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import javax.net.SocketFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;

/**
 * Talks to Zimbra's LDAP through a connection pool. The pool repeats StartTLS and the login when it replaces
 * a dropped connection. LDAPConnection's own auto-reconnect does not, and would go on without encryption.
 */
public class UnboundIdLdapAdapter implements AccountDiscovery, ZimbraLdapExporter, Closeable {

    private static final long CONNECT_TIMEOUT_MILLIS = 30_000;

    private static final long DEFAULT_RESPONSE_TIMEOUT_MILLIS = 600_000;

    /** The same as the highest maxParallelProcesses, so the pool never holds work back. */
    private static final int MAX_POOL_CONNECTIONS = 256;

    private final String host;
    private final int port;
    private final String bindDn;
    private final String bindPassword;
    private final boolean startTls;
    private final String caCertificatePath;
    private final boolean trustAllCertificates;
    private final boolean backupInactiveAccounts;
    private final long responseTimeoutMillis;
    private final Object poolLock = new Object();
    private volatile LDAPConnectionPool pool;

    public UnboundIdLdapAdapter(
            String url,
            String bindDn,
            String bindPassword,
            boolean startTls,
            String caCertificatePath,
            boolean trustAllCertificates,
            boolean backupInactiveAccounts) {
        this(
                url,
                bindDn,
                bindPassword,
                startTls,
                caCertificatePath,
                trustAllCertificates,
                backupInactiveAccounts,
                DEFAULT_RESPONSE_TIMEOUT_MILLIS);
    }

    public UnboundIdLdapAdapter(
            String url,
            String bindDn,
            String bindPassword,
            boolean startTls,
            String caCertificatePath,
            boolean trustAllCertificates,
            boolean backupInactiveAccounts,
            long responseTimeoutMillis) {
        LDAPURL parsedUrl;
        try {
            parsedUrl = new LDAPURL(url);
        } catch (LDAPException e) {
            throw new IllegalArgumentException("Invalid LDAP URL: " + url, e);
        }
        this.host = parsedUrl.getHost();
        this.port = parsedUrl.getPort();
        this.bindDn = bindDn;
        this.bindPassword = bindPassword;
        this.startTls = startTls;
        this.caCertificatePath = caCertificatePath;
        this.trustAllCertificates = trustAllCertificates;
        this.responseTimeoutMillis = responseTimeoutMillis;
        this.backupInactiveAccounts = backupInactiveAccounts;
    }

    @Override
    public List<String> discover(LdapObjectType type) throws IOException {
        return search("", type);
    }

    @Override
    public List<String> discoverForDomain(LdapObjectType type, String domain) throws IOException {
        return search(domainBaseDn(domain), type);
    }

    @Override
    public void export(String identifier, LdapObjectType type, OutputStream destination) throws IOException {
        if (type == LdapObjectType.DOMAIN) {
            throw new UnsupportedOperationException(
                    "UnboundIdLdapAdapter.export() does not support LdapObjectType.DOMAIN");
        }
        Filter filter;
        try {
            filter = Filter.createANDFilter(
                    Filter.createORFilter(
                            Filter.createEqualityFilter("mail", identifier),
                            Filter.createEqualityFilter("uid", identifier)),
                    Filter.create(type.objectFilter()));
        } catch (LDAPException e) {
            throw new IOException("Invalid LDAP filter for object type " + type, e);
        }
        try {
            SearchRequest searchRequest = new SearchRequest("", SearchScope.SUB, filter);
            SearchResult searchResult = pool().search(searchRequest);
            LDIFWriter ldifWriter = new LDIFWriter(destination);
            for (Entry entry : searchResult.getSearchEntries()) {
                ldifWriter.writeEntry(entry);
            }
            ldifWriter.flush();
        } catch (LDAPException e) {
            throw new IOException(
                    "Failed to export " + identifier + " from Zimbra LDAP at " + host + ":" + port, e);
        }
    }

    @Override
    public void exportDomain(String domain, OutputStream destination) throws IOException {
        try {
            SearchRequest searchRequest = new SearchRequest(
                    domainBaseDn(domain), SearchScope.BASE, LdapObjectType.DOMAIN.objectFilter());
            SearchResult searchResult = pool().search(searchRequest);
            LDIFWriter ldifWriter = new LDIFWriter(destination);
            for (Entry entry : searchResult.getSearchEntries()) {
                ldifWriter.writeEntry(entry);
            }
            ldifWriter.flush();
        } catch (LDAPException e) {
            throw new IOException(
                    "Failed to export domain " + domain + " from Zimbra LDAP at " + host + ":" + port, e);
        }
    }

    /**
     * Replaces the entry, so for a moment it does not exist. If adding the new one fails, the old one is put
     * back. If the old one could not be deleted, it stays and that counts as success.
     */
    @Override
    public void restore(LdapObjectType type, InputStream source) throws IOException {
        Entry entry = readEntry(source);
        try {
            LDAPConnectionPool connectionPool = pool();
            Entry replaced = fetchEntry(connectionPool, entry.getDN());
            deleteRecursively(connectionPool, entry.getDN());
            try {
                connectionPool.add(entry);
            } catch (LDAPException addFailure) {
                if (addFailure.getResultCode() == ResultCode.ENTRY_ALREADY_EXISTS) {
                    return;
                }
                if (replaced != null) {
                    reAddBestEffort(connectionPool, replaced);
                }
                throw addFailure;
            }
        } catch (LDAPException e) {
            throw new IOException(
                    "Failed to restore " + entry.getDN() + " to Zimbra LDAP at " + host + ":" + port, e);
        }
    }

    private static Entry fetchEntry(LDAPConnectionPool connectionPool, String dn) {
        try {
            return connectionPool.getEntry(dn);
        } catch (LDAPException e) {
            return null;
        }
    }

    private static void reAddBestEffort(LDAPConnectionPool connectionPool, Entry entry) {
        try {
            connectionPool.add(entry);
        } catch (LDAPException ignored) {
        }
    }

    /** Never deletes anything, so it is safe to run again. */
    @Override
    public void restoreDomain(InputStream source) throws IOException {
        Entry entry = readEntry(source);
        try {
            pool().add(entry);
        } catch (LDAPException e) {
            if (e.getResultCode() == ResultCode.ENTRY_ALREADY_EXISTS) {
                return;
            }
            throw new IOException(
                    "Failed to restore domain " + entry.getDN() + " to Zimbra LDAP at " + host + ":" + port, e);
        }
    }

    private static Entry readEntry(InputStream source) throws IOException {
        try (LDIFReader ldifReader = new LDIFReader(source)) {
            Entry entry = ldifReader.readEntry();
            if (entry == null) {
                throw new IOException("No LDAP entry found in restore source");
            }
            return entry;
        } catch (LDIFException e) {
            throw new IOException("Invalid LDIF content in restore source", e);
        }
    }

    private static void deleteRecursively(LDAPConnectionPool connectionPool, String dn) {
        try {
            SearchResult children =
                    connectionPool.search(dn, SearchScope.ONE, Filter.createPresenceFilter("objectClass"));
            for (SearchResultEntry child : children.getSearchEntries()) {
                deleteRecursively(connectionPool, child.getDN());
            }
            connectionPool.delete(dn);
        } catch (LDAPException ignored) {
        }
    }

    private String searchFilter(LdapObjectType type) {
        if (type == LdapObjectType.ACCOUNT && !backupInactiveAccounts) {
            return "(&" + type.objectFilter() + "(zimbraAccountStatus=active))";
        }
        return type.objectFilter();
    }

    private static final Pattern DOMAIN_PATTERN = Identifiers.DOMAIN;

    /**
     * The domain goes into the DN as plain text, so a "," or "=" could point the search somewhere else. Names
     * given with --domain are not checked in BackupService, so check here.
     */
    private static String domainBaseDn(String domain) throws IOException {
        if (!DOMAIN_PATTERN.matcher(domain).matches()) {
            throw new IOException("Invalid domain name: " + domain);
        }
        StringBuilder baseDn = new StringBuilder();
        for (String label : domain.split("\\.")) {
            if (baseDn.length() > 0) {
                baseDn.append(',');
            }
            baseDn.append("dc=").append(label);
        }
        return baseDn.toString();
    }

    private List<String> search(String baseDn, LdapObjectType type) throws IOException {
        try {
            SearchRequest searchRequest =
                    new SearchRequest(baseDn, SearchScope.SUB, searchFilter(type), type.attributeName());
            SearchResult searchResult = pool().search(searchRequest);
            List<String> values = new ArrayList<>();
            for (Entry entry : searchResult.getSearchEntries()) {
                String value = entry.getAttributeValue(type.attributeName());
                if (value != null) {
                    values.add(value);
                }
            }
            return values;
        } catch (LDAPException e) {
            throw new IOException("Failed to search Zimbra LDAP at " + host + ":" + port, e);
        }
    }

    /** Only used by tests, to check connection errors. Everything else uses the pool. */
    LDAPConnection connect() throws IOException {
        LDAPConnection connection = null;
        try {
            connection = new LDAPConnection(connectionOptions(), host, port);
            if (startTls) {
                SSLContext sslContext = startTlsSslContext();
                ExtendedResult startTlsResult =
                        connection.processExtendedOperation(new StartTLSExtendedRequest(sslContext));
                if (startTlsResult.getResultCode() != ResultCode.SUCCESS) {
                    throw new LDAPException(
                            startTlsResult.getResultCode(),
                            "StartTLS negotiation failed: " + startTlsResult.getDiagnosticMessage());
                }
            }
            connection.bind(bindDn, bindPassword);
            return connection;
        } catch (LDAPException | GeneralSecurityException e) {
            if (connection != null) {
                connection.close();
            }
            throw new IOException(connectFailureMessage(e), e);
        }
    }

    private String connectFailureMessage(Throwable failure) {
        if (!isCertificateValidationFailure(failure)) {
            return "Failed to connect to Zimbra LDAP at " + host + ":" + port;
        }
        return "Failed to connect to Zimbra LDAP at " + host + ":" + port + ": TLS certificate validation failed."
                + " If this server uses a self-signed certificate - the common case when migrating from the 1.2"
                + " bash tool, which always trusted the LDAP server certificate unconditionally - configure"
                + " zimbraLdap.caCertificatePath, or set zimbraLdap.trustAllCertificates: true (and"
                + " allowInsecure: true) to opt back into that behavior.";
    }

    private static boolean isCertificateValidationFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof CertificateException || cause instanceof SSLHandshakeException) {
                return true;
            }
        }
        return false;
    }

    private LDAPConnectionPool pool() throws IOException {
        LDAPConnectionPool existing = pool;
        if (existing != null) {
            return existing;
        }
        synchronized (poolLock) {
            if (pool == null) {
                pool = createPool();
            }
            return pool;
        }
    }

    private LDAPConnectionPool createPool() throws IOException {
        try {
            ServerSet serverSet = new SingleServerSet(host, port, SocketFactory.getDefault(), connectionOptions());
            BindRequest bindRequest = new SimpleBindRequest(bindDn, bindPassword);
            PostConnectProcessor postConnectProcessor =
                    startTls ? new StartTLSPostConnectProcessor(startTlsSslContext()) : null;
            return new LDAPConnectionPool(serverSet, bindRequest, 1, MAX_POOL_CONNECTIONS, postConnectProcessor);
        } catch (LDAPException | GeneralSecurityException e) {
            throw new IOException(connectFailureMessage(e), e);
        }
    }

    private LDAPConnectionOptions connectionOptions() {
        LDAPConnectionOptions options = new LDAPConnectionOptions();
        options.setConnectTimeoutMillis((int) CONNECT_TIMEOUT_MILLIS);
        options.setResponseTimeoutMillis(responseTimeoutMillis);
        return options;
    }

    private SSLContext startTlsSslContext() throws GeneralSecurityException {
        if (caCertificatePath != null) {
            return new SSLUtil(CaCertificateFile.trustManager("zimbraLdap.caCertificatePath", caCertificatePath))
                    .createSSLContext();
        }
        if (trustAllCertificates) {
            return new SSLUtil(new TrustAllTrustManager()).createSSLContext();
        }
        return new SSLUtil().createSSLContext();
    }

    @Override
    public void close() {
        LDAPConnectionPool existing = pool;
        if (existing != null) {
            existing.close();
        }
    }

    LDAPConnectionPoolStatistics poolStatistics() throws IOException {
        return pool().getConnectionPoolStatistics();
    }
}
