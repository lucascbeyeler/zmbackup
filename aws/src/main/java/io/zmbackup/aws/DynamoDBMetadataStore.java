package io.zmbackup.aws;

import io.zmbackup.core.domain.BackupAccountRecord;
import io.zmbackup.core.domain.BackupSession;
import io.zmbackup.core.domain.BackupType;
import io.zmbackup.core.domain.HumanReadableSize;
import io.zmbackup.core.domain.SessionStatus;
import io.zmbackup.core.port.MetadataStore;
import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClientBuilder;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BatchGetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.BatchGetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.BatchWriteItemRequest;
import software.amazon.awssdk.services.dynamodb.model.BatchWriteItemResponse;
import software.amazon.awssdk.services.dynamodb.model.DeleteItemRequest;
import software.amazon.awssdk.services.dynamodb.model.DeleteRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.KeysAndAttributes;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.dynamodb.model.ScanResponse;
import software.amazon.awssdk.services.dynamodb.model.WriteRequest;

/**
 * Keeps session records in DynamoDB. It never creates the tables: that can take minutes, too long for a
 * command.
 */
public final class DynamoDBMetadataStore implements MetadataStore {

    /**
     * The account table is keyed by email. Without this index, finding a session's accounts would read the
     * whole table.
     */
    static final String SESSION_ID_INDEX = "sessionId-index";

    /** DynamoDB's limits per request: 100 reads, 25 writes. */
    private static final int BATCH_GET_SIZE = 100;
    private static final int BATCH_WRITE_SIZE = 25;
    private static final int MAX_UNPROCESSED_KEYS_RETRIES = 8;
    private static final long UNPROCESSED_KEYS_BASE_BACKOFF_MILLIS = 50;
    /** More than one, because the newest session may still be running and must be skipped. */
    private static final int RECENT_CANDIDATE_LIMIT = 5;

    private final DynamoDbClient client;
    private final String sessionTable;
    private final String accountTable;

    public DynamoDBMetadataStore(String region, String sessionTable, String accountTable, URI endpointOverride) {
        this.sessionTable = Objects.requireNonNull(sessionTable, "sessionTable must not be null");
        this.accountTable = Objects.requireNonNull(accountTable, "accountTable must not be null");
        DynamoDbClientBuilder builder =
                DynamoDbClient.builder().region(Region.of(Objects.requireNonNull(region, "region must not be null")));
        if (endpointOverride != null) {
            builder.endpointOverride(endpointOverride);
        }
        this.client = builder.build();
    }

    @Override
    public void save(BackupSession session) throws IOException {
        Map<String, AttributeValue> item = new HashMap<>();
        item.put("sessionId", AttributeValue.fromS(session.sessionId()));
        item.put("type", AttributeValue.fromS(session.type().sessionPrefix()));
        item.put("status", AttributeValue.fromS(session.status().dbValue()));
        item.put("initialDate", AttributeValue.fromS(toDb(session.startedAt())));
        if (session.completedAt() != null) {
            item.put("conclusionDate", AttributeValue.fromS(toDb(session.completedAt())));
        }
        if (session.size() != null) {
            item.put("size", AttributeValue.fromN(Long.toString(session.size())));
        }
        try {
            client.putItem(PutItemRequest.builder().tableName(sessionTable).item(item).build());
        } catch (SdkException e) {
            throw new IOException(e);
        }
    }

    @Override
    public Optional<BackupSession> findSession(String sessionId) throws IOException {
        try {
            GetItemResponse response = client.getItem(GetItemRequest.builder()
                    .tableName(sessionTable)
                    .key(Map.of("sessionId", AttributeValue.fromS(sessionId)))
                    .build());
            return response.hasItem() ? Optional.of(mapSession(response.item())) : Optional.empty();
        } catch (SdkException e) {
            throw new IOException(e);
        }
    }

    @Override
    public List<BackupSession> listSessions() throws IOException {
        try {
            List<BackupSession> sessions = new ArrayList<>();
            Map<String, AttributeValue> lastKey = null;
            do {
                ScanRequest.Builder requestBuilder = ScanRequest.builder().tableName(sessionTable);
                if (lastKey != null) {
                    requestBuilder.exclusiveStartKey(lastKey);
                }
                ScanResponse response = client.scan(requestBuilder.build());
                for (Map<String, AttributeValue> item : response.items()) {
                    sessions.add(mapSession(item));
                }
                lastKey = response.lastEvaluatedKey();
            } while (lastKey != null && !lastKey.isEmpty());
            return sessions;
        } catch (SdkException e) {
            throw new IOException(e);
        }
    }

    @Override
    public List<BackupSession> findSessionsCompletedBefore(Instant cutoff) throws IOException {
        try {
            List<BackupSession> sessions = new ArrayList<>();
            Map<String, AttributeValue> lastKey = null;
            do {
                ScanRequest.Builder requestBuilder = ScanRequest.builder()
                        .tableName(sessionTable)
                        .filterExpression("attribute_exists(conclusionDate) AND conclusionDate < :cutoff")
                        .expressionAttributeValues(Map.of(":cutoff", AttributeValue.fromS(toDb(cutoff))));
                if (lastKey != null) {
                    requestBuilder.exclusiveStartKey(lastKey);
                }
                ScanResponse response = client.scan(requestBuilder.build());
                for (Map<String, AttributeValue> item : response.items()) {
                    sessions.add(mapSession(item));
                }
                lastKey = response.lastEvaluatedKey();
            } while (lastKey != null && !lastKey.isEmpty());
            return sessions;
        } catch (SdkException e) {
            throw new IOException(e);
        }
    }

    @Override
    public void deleteSession(String sessionId) throws IOException {
        deleteAccountItems(findAccountsForSession(sessionId));
        deleteSessionItem(sessionId);
    }

    @Override
    public int truncate() throws IOException {
        List<BackupSession> sessions = listSessions();
        for (BackupSession session : sessions) {
            deleteSession(session.sessionId());
        }
        return sessions.size();
    }

    @Override
    public void recordAccountBackup(BackupAccountRecord record) throws IOException {
        Map<String, AttributeValue> item = new HashMap<>();
        item.put("email", AttributeValue.fromS(record.email()));
        item.put("sessionId", AttributeValue.fromS(record.sessionId()));
        item.put("accountSize", AttributeValue.fromN(Long.toString(record.size())));
        item.put("initialDate", AttributeValue.fromS(toDb(record.startedAt())));
        if (record.completedAt() != null) {
            item.put("conclusionDate", AttributeValue.fromS(toDb(record.completedAt())));
        }
        try {
            client.putItem(PutItemRequest.builder().tableName(accountTable).item(item).build());
        } catch (SdkException e) {
            throw new IOException(e);
        }
    }

    @Override
    public List<BackupAccountRecord> findAccountsForSession(String sessionId) throws IOException {
        try {
            List<BackupAccountRecord> records = new ArrayList<>();
            Map<String, AttributeValue> lastKey = null;
            do {
                QueryRequest.Builder requestBuilder = QueryRequest.builder()
                        .tableName(accountTable)
                        .indexName(SESSION_ID_INDEX)
                        .keyConditionExpression("sessionId = :sessionId")
                        .expressionAttributeValues(Map.of(":sessionId", AttributeValue.fromS(sessionId)));
                if (lastKey != null) {
                    requestBuilder.exclusiveStartKey(lastKey);
                }
                QueryResponse response = client.query(requestBuilder.build());
                for (Map<String, AttributeValue> item : response.items()) {
                    records.add(mapAccount(item));
                }
                lastKey = response.lastEvaluatedKey();
            } while (lastKey != null && !lastKey.isEmpty());
            return records;
        } catch (SdkException e) {
            throw new IOException(e);
        }
    }

    @Override
    public Optional<Instant> lastSuccessfulBackupTime(String email) throws IOException {
        List<BackupAccountRecord> candidates = new ArrayList<>();
        for (String prefix : BackupType.mailboxSessionPrefixes()) {
            candidates.addAll(queryMostRecentByPrefix(email, prefix, RECENT_CANDIDATE_LIMIT));
        }
        if (candidates.isEmpty()) {
            return Optional.empty();
        }
        Set<String> sessionIds = new HashSet<>();
        for (BackupAccountRecord candidate : candidates) {
            sessionIds.add(candidate.sessionId());
        }
        Set<String> nonInProgress = nonInProgressSessionIds(sessionIds);
        Instant latest = null;
        for (BackupAccountRecord candidate : candidates) {
            if (!nonInProgress.contains(candidate.sessionId()) || candidate.completedAt() == null) {
                continue;
            }
            if (latest == null || candidate.completedAt().isAfter(latest)) {
                latest = candidate.completedAt();
            }
        }
        return Optional.ofNullable(latest);
    }

    @Override
    public boolean backedUpSince(String identifier, BackupType type, Instant since) throws IOException {
        for (String prefix : type.conflictingSessionPrefixes()) {
            for (BackupAccountRecord record : queryMostRecentByPrefix(identifier, prefix, RECENT_CANDIDATE_LIMIT)) {
                if (record.completedAt() != null && record.completedAt().isAfter(since)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Reads only the newest records of one type, so the cost does not grow with the account's history.
     * Session IDs of one type sort by time, because their timestamp has a fixed width.
     */
    private List<BackupAccountRecord> queryMostRecentByPrefix(String email, String prefix, int limit)
            throws IOException {
        try {
            QueryResponse response = client.query(QueryRequest.builder()
                    .tableName(accountTable)
                    .keyConditionExpression("email = :email and begins_with(sessionId, :prefix)")
                    .expressionAttributeValues(Map.of(
                            ":email", AttributeValue.fromS(email),
                            ":prefix", AttributeValue.fromS(prefix)))
                    .scanIndexForward(false)
                    .limit(limit)
                    .build());
            List<BackupAccountRecord> records = new ArrayList<>(response.items().size());
            for (Map<String, AttributeValue> item : response.items()) {
                records.add(mapAccount(item));
            }
            return records;
        } catch (SdkException e) {
            throw new IOException(e);
        }
    }

    private Set<String> nonInProgressSessionIds(Set<String> sessionIds) throws IOException {
        if (sessionIds.isEmpty()) {
            return Set.of();
        }
        Set<String> result = new HashSet<>();
        List<String> ids = new ArrayList<>(sessionIds);
        for (int start = 0; start < ids.size(); start += BATCH_GET_SIZE) {
            result.addAll(batchGetNonInProgress(ids.subList(start, Math.min(start + BATCH_GET_SIZE, ids.size()))));
        }
        return result;
    }

    private Set<String> batchGetNonInProgress(List<String> sessionIds) throws IOException {
        try {
            List<Map<String, AttributeValue>> keys = new ArrayList<>();
            for (String sessionId : sessionIds) {
                keys.add(Map.of("sessionId", AttributeValue.fromS(sessionId)));
            }
            Set<String> result = new HashSet<>();
            Map<String, KeysAndAttributes> requestItems =
                    new HashMap<>(Map.of(sessionTable, KeysAndAttributes.builder().keys(keys).build()));
            int attempt = 0;
            while (!requestItems.isEmpty()) {
                if (attempt > 0) {
                    sleepBeforeRetry(attempt);
                }
                if (attempt >= MAX_UNPROCESSED_KEYS_RETRIES) {
                    throw new IOException("Gave up waiting for DynamoDB to process BatchGetItem keys against "
                            + sessionTable + " after " + attempt + " retries");
                }
                BatchGetItemResponse response =
                        client.batchGetItem(BatchGetItemRequest.builder().requestItems(requestItems).build());
                for (Map<String, AttributeValue> item :
                        response.responses().getOrDefault(sessionTable, List.of())) {
                    if (!SessionStatus.IN_PROGRESS.dbValue().equals(item.get("status").s())) {
                        result.add(item.get("sessionId").s());
                    }
                }
                requestItems = response.unprocessedKeys();
                attempt++;
            }
            return result;
        } catch (SdkException e) {
            throw new IOException(e);
        }
    }

    /**
     * DynamoDB may handle only part of a batch when it is busy. Retrying at once would only add to the load.
     */
    private static void sleepBeforeRetry(int attempt) throws IOException {
        try {
            Thread.sleep(UNPROCESSED_KEYS_BASE_BACKOFF_MILLIS << Math.min(attempt, 10));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while backing off retrying unprocessed DynamoDB keys", e);
        }
    }

    private void deleteAccountItems(List<BackupAccountRecord> records) throws IOException {
        if (records.isEmpty()) {
            return;
        }
        List<WriteRequest> writeRequests = new ArrayList<>(records.size());
        for (BackupAccountRecord record : records) {
            writeRequests.add(WriteRequest.builder()
                    .deleteRequest(DeleteRequest.builder()
                            .key(Map.of(
                                    "email", AttributeValue.fromS(record.email()),
                                    "sessionId", AttributeValue.fromS(record.sessionId())))
                            .build())
                    .build());
        }
        for (int start = 0; start < writeRequests.size(); start += BATCH_WRITE_SIZE) {
            batchWriteAccountItems(writeRequests.subList(start, Math.min(start + BATCH_WRITE_SIZE, writeRequests.size())));
        }
    }

    private void batchWriteAccountItems(List<WriteRequest> writeRequests) throws IOException {
        try {
            Map<String, List<WriteRequest>> requestItems = new HashMap<>(Map.of(accountTable, writeRequests));
            int attempt = 0;
            while (!requestItems.isEmpty()) {
                if (attempt > 0) {
                    sleepBeforeRetry(attempt);
                }
                if (attempt >= MAX_UNPROCESSED_KEYS_RETRIES) {
                    throw new IOException("Gave up waiting for DynamoDB to process BatchWriteItem requests against "
                            + accountTable + " after " + attempt + " retries");
                }
                BatchWriteItemResponse response =
                        client.batchWriteItem(BatchWriteItemRequest.builder().requestItems(requestItems).build());
                requestItems = response.unprocessedItems();
                attempt++;
            }
        } catch (SdkException e) {
            throw new IOException(e);
        }
    }

    private void deleteSessionItem(String sessionId) throws IOException {
        try {
            client.deleteItem(DeleteItemRequest.builder()
                    .tableName(sessionTable)
                    .key(Map.of("sessionId", AttributeValue.fromS(sessionId)))
                    .build());
        } catch (SdkException e) {
            throw new IOException(e);
        }
    }

    private static BackupSession mapSession(Map<String, AttributeValue> item) {
        return new BackupSession(
                item.get("sessionId").s(),
                BackupType.fromSessionPrefix(item.get("type").s()),
                SessionStatus.fromDbValue(item.get("status").s()),
                fromDb(item.get("initialDate").s()),
                item.containsKey("conclusionDate") ? fromDb(item.get("conclusionDate").s()) : null,
                item.containsKey("size") ? readSize(item.get("size")) : null);
    }

    private static BackupAccountRecord mapAccount(Map<String, AttributeValue> item) {
        return new BackupAccountRecord(
                null,
                item.get("sessionId").s(),
                item.get("email").s(),
                readSize(item.get("accountSize")),
                fromDb(item.get("initialDate").s()),
                item.containsKey("conclusionDate") ? fromDb(item.get("conclusionDate").s()) : null);
    }

    /**
     * Old versions saved sizes as text, and existing items are never rewritten, so both forms must be read.
     */
    private static long readSize(AttributeValue value) {
        return value.n() != null ? Long.parseLong(value.n()) : HumanReadableSize.parseApprox(value.s());
    }

    private static String toDb(Instant instant) {
        return instant.toString();
    }

    private static Instant fromDb(String value) {
        return Instant.parse(value);
    }
}
