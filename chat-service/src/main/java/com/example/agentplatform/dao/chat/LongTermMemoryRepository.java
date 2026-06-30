package com.example.agentplatform.dao.chat;

import com.example.agentplatform.controller.chat.*;
import com.example.agentplatform.service.chat.*;
import com.example.agentplatform.domain.chat.*;
import com.example.agentplatform.dao.chat.*;
import com.example.agentplatform.util.chat.*;
import com.example.agentplatform.util.chat.client.*;
import com.example.agentplatform.util.chat.embedding.*;
import com.example.agentplatform.util.chat.redis.*;
import com.example.agentplatform.util.chat.vector.*;

import java.sql.Timestamp;

import java.time.Instant;
import java.util.*;

public class LongTermMemoryRepository {
    private final LongTermMemoryMapper mapper;

    public LongTermMemoryRepository(LongTermMemoryMapper mapper) {
        this.mapper = mapper;
    }

    public void initializeSchema() {
        mapper.createMemoryTable();
        migrateMemoryTable();
        mapper.createMemoryLogTable();
        mapper.createMemorySettingTable();
    }

    private void migrateMemoryTable() {
        List<Runnable> migrations = List.of(
                mapper::addSummaryColumn,
                mapper::addCollectionNameColumn,
                mapper::addConfidenceScoreColumn,
                mapper::addStatusColumn,
                mapper::addScopeTypeColumn,
                mapper::addScopeIdColumn,
                mapper::addSourceTypeColumn,
                mapper::addAccessCountColumn,
                mapper::addLastAccessTimeColumn,
                mapper::addExpireTimeColumn,
                mapper::addReplacedByColumn,
                mapper::addVersionColumn,
                mapper::addMetadataColumn
        );
        migrations.forEach(migration -> {
            try {
                migration.run();
            } catch (RuntimeException exception) {
                if (!isDuplicateColumnError(exception)) {
                    throw exception;
                }
            }
        });
    }

    private boolean isDuplicateColumnError(Throwable throwable) {
        Throwable current = throwable;
        while (current != null) {
            String message = current.getMessage();
            if (message != null) {
                String lower = message.toLowerCase(Locale.ROOT);
                if (lower.contains("duplicate column")
                        || lower.contains("column already exists")
                        || lower.contains("already exists")) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    public LongTermMemoryRecord insert(MemoryCandidate candidate, String userId, String scopeType, String scopeId) {
        Instant now = Instant.now();
        LongTermMemoryInsertRow row = new LongTermMemoryInsertRow();
        row.setUserId(userId);
        row.setMemoryType(candidate.memoryType());
        row.setContent(candidate.content());
        row.setSummary(candidate.summary());
        row.setImportanceScore(candidate.importanceScore());
        row.setConfidenceScore(candidate.confidenceScore());
        row.setScopeType(scopeType);
        row.setScopeId(scopeId);
        row.setSourceSessionId(candidate.sourceSessionId());
        row.setSourceMessageId(candidate.sourceMessageId());
        row.setSourceType(candidate.sourceType());
        row.setExpireTime(candidate.expireTime() == null ? null : Timestamp.from(candidate.expireTime()));
        row.setVersion(1);
        row.setMetadata(candidate.metadata());
        row.setCreateTime(Timestamp.from(now));
        row.setUpdateTime(Timestamp.from(now));
        mapper.insertMemory(row);
        long id = Objects.requireNonNull(row.getId()).longValue();
        return findById(userId, id).orElseThrow();
    }

    public LongTermMemoryRecord insert(MemoryCandidate candidate, String userId, String scopeType, String scopeId, int version) {
        Instant now = Instant.now();
        LongTermMemoryInsertRow row = new LongTermMemoryInsertRow();
        row.setUserId(userId);
        row.setMemoryType(candidate.memoryType());
        row.setContent(candidate.content());
        row.setSummary(candidate.summary());
        row.setImportanceScore(candidate.importanceScore());
        row.setConfidenceScore(candidate.confidenceScore());
        row.setScopeType(scopeType);
        row.setScopeId(scopeId);
        row.setSourceSessionId(candidate.sourceSessionId());
        row.setSourceMessageId(candidate.sourceMessageId());
        row.setSourceType(candidate.sourceType());
        row.setExpireTime(candidate.expireTime() == null ? null : Timestamp.from(candidate.expireTime()));
        row.setVersion(Math.max(1, version));
        row.setMetadata(candidate.metadata());
        row.setCreateTime(Timestamp.from(now));
        row.setUpdateTime(Timestamp.from(now));
        mapper.insertMemory(row);
        long id = Objects.requireNonNull(row.getId()).longValue();
        return findById(userId, id).orElseThrow();
    }

    public Optional<LongTermMemoryRecord> findById(String userId, long id) {
        return mapper.findById(userId, id).stream().findFirst().map(this::record);
    }

    public List<LongTermMemoryRecord> list(String userId, String status) {
        return mapper.list(userId, status).stream().map(this::record).toList();
    }

    public List<LongTermMemoryRecord> listPending(int limit) {
        return mapper.listPending(Math.max(1, limit)).stream().map(this::record).toList();
    }

    public List<LongTermMemoryRecord> listAll(String userId) {
        return mapper.listAll(userId).stream().map(this::record).toList();
    }

    public List<LongTermMemoryRecord> listExpirable(String userId, Instant now) {
        return mapper.listExpirable(userId, Timestamp.from(now)).stream().map(this::record).toList();
    }

    public List<LongTermMemoryRecord> listStaleActive(String userId, Instant cutoff, double maxImportance) {
        return mapper.listStaleActive(userId, Timestamp.from(cutoff), maxImportance).stream().map(this::record).toList();
    }

    public List<LongTermMemoryRecord> findActiveByIds(String userId, List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        return mapper.findActiveByIds(userId, ids).stream().map(this::record).toList();
    }

    public List<LongTermMemoryRecord> findRecallableByIds(String userId, List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        return mapper.findRecallableByIds(userId, ids).stream().map(this::record).toList();
    }

    public List<LongTermMemoryRecord> findRecallableByIds(String userId, String scopeType, String scopeId, List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        return mapper.findRecallableByIdsInScope(userId, scopeType, scopeId, ids).stream().map(this::record).toList();
    }

    public boolean markActive(String userId, long id, String vectorId, String collectionName) {
        return mapper.markActive(userId, id, vectorId, collectionName, Timestamp.from(Instant.now())) > 0;
    }

    public boolean markDeleted(String userId, long id) {
        return mapper.markDeleted(userId, id, Timestamp.from(Instant.now())) > 0;
    }

    public int clear(String userId) {
        return mapper.clear(userId, Timestamp.from(Instant.now()));
    }

    public void touch(String userId, List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return;
        }
        Timestamp now = Timestamp.from(Instant.now());
        mapper.touch(userId, ids, now, now);
    }

    public boolean updateStatus(String userId, long id, String status, Long replacedBy) {
        return mapper.updateStatus(userId, id, status, replacedBy, Timestamp.from(Instant.now())) > 0;
    }

    public int expireDue(String userId) {
        return mapper.markExpiredBefore(userId, Timestamp.from(Instant.now()));
    }

    public int decayStale(String userId, Instant cutoff, double maxImportance) {
        return mapper.decayStaleMemories(userId, Timestamp.from(cutoff), maxImportance, Timestamp.from(Instant.now()));
    }

    public Map<String, Long> countByStatus(String userId) {
        return counts(mapper.countByStatus(userId));
    }

    public Map<String, Long> countLogActions(String userId) {
        return counts(mapper.countLogActions(userId));
    }

    public List<MemoryLogEntry> logsByMemoryId(String userId, long memoryId) {
        return mapper.logsByMemoryId(userId, memoryId).stream()
                .map(row -> new MemoryLogEntry(
                        longColumn(row, "id"),
                        longColumn(row, "memory_id"),
                        stringColumn(row, "action"),
                        stringColumn(row, "operator"),
                        stringColumn(row, "before_content"),
                        stringColumn(row, "after_content"),
                        instantColumn(row, "create_time")
                ))
                .toList();
    }

    public MemorySetting settings(String userId) {
        return mapper.settings(userId).stream()
                .map(row -> new MemorySetting(stringColumn(row, "user_id"), booleanColumn(row, "enable_write"), booleanColumn(row, "enable_recall")))
                .findFirst()
                .orElseGet(() -> {
                    saveSettings(userId, true, true);
                    return new MemorySetting(userId, true, true);
                });
    }

    public void saveSettings(String userId, boolean enableWrite, boolean enableRecall) {
        Timestamp now = Timestamp.from(Instant.now());
        mapper.saveSettings(userId, enableWrite, enableRecall, now, now);
    }

    public void log(long memoryId, String action, String operator, String before, String after) {
        mapper.log(memoryId, action, operator, before, after, Timestamp.from(Instant.now()));
    }

    private LongTermMemoryRecord record(Map<String, Object> row) {
        return new LongTermMemoryRecord(
                longColumn(row, "id"),
                stringColumn(row, "user_id"),
                stringColumn(row, "memory_type"),
                stringColumn(row, "content"),
                stringColumn(row, "summary"),
                stringColumn(row, "vector_id"),
                stringColumn(row, "collection_name"),
                doubleColumn(row, "importance_score"),
                doubleColumn(row, "confidence_score"),
                stringColumn(row, "status"),
                stringColumn(row, "scope_type"),
                stringColumn(row, "scope_id"),
                stringColumn(row, "source_session_id"),
                stringColumn(row, "source_message_id"),
                stringColumn(row, "source_type"),
                intColumn(row, "access_count"),
                nullableInstantColumn(row, "last_access_time"),
                nullableInstantColumn(row, "expire_time"),
                nullableLongColumn(row, "replaced_by"),
                intColumn(row, "version"),
                stringColumn(row, "metadata"),
                instantColumn(row, "create_time"),
                instantColumn(row, "update_time")
        );
    }

    private Map<String, Long> counts(List<Map<String, Object>> rows) {
        Map<String, Long> result = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            result.put(stringColumn(row, "name"), longColumn(row, "count"));
        }
        return result;
    }

    private String stringColumn(Map<String, Object> row, String column) {
        Object value = columnValue(row, column);
        return value == null ? "" : String.valueOf(value);
    }

    private long longColumn(Map<String, Object> row, String column) {
        Object value = columnValue(row, column);
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (Exception ignored) {
            return 0;
        }
    }

    private Long nullableLongColumn(Map<String, Object> row, String column) {
        Object value = columnValue(row, column);
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (Exception ignored) {
            return null;
        }
    }

    private int intColumn(Map<String, Object> row, String column) {
        Object value = columnValue(row, column);
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value));
        } catch (Exception ignored) {
            return 0;
        }
    }

    private double doubleColumn(Map<String, Object> row, String column) {
        Object value = columnValue(row, column);
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        try {
            return Double.parseDouble(String.valueOf(value));
        } catch (Exception ignored) {
            return 0;
        }
    }

    private boolean booleanColumn(Map<String, Object> row, String column) {
        Object value = columnValue(row, column);
        if (value instanceof Boolean bool) {
            return bool;
        }
        if (value instanceof Number number) {
            return number.intValue() != 0;
        }
        return Boolean.parseBoolean(String.valueOf(value));
    }

    private Instant instantColumn(Map<String, Object> row, String column) {
        Instant value = nullableInstantColumn(row, column);
        return value == null ? Instant.now() : value;
    }

    private Instant nullableInstantColumn(Map<String, Object> row, String column) {
        Object value = columnValue(row, column);
        if (value == null) {
            return null;
        }
        if (value instanceof Timestamp timestamp) {
            return timestamp.toInstant();
        }
        if (value instanceof java.util.Date date) {
            return date.toInstant();
        }
        try {
            return Instant.parse(String.valueOf(value));
        } catch (Exception ignored) {
            return null;
        }
    }

    private Object columnValue(Map<String, Object> row, String column) {
        if (row.containsKey(column)) {
            return row.get(column);
        }
        String camelCase = toCamelCase(column);
        if (row.containsKey(camelCase)) {
            return row.get(camelCase);
        }
        String upperCase = column.toUpperCase(Locale.ROOT);
        if (row.containsKey(upperCase)) {
            return row.get(upperCase);
        }
        return null;
    }

    private String toCamelCase(String value) {
        StringBuilder result = new StringBuilder();
        boolean upperNext = false;
        for (char ch : value.toCharArray()) {
            if (ch == '_') {
                upperNext = true;
            } else if (upperNext) {
                result.append(Character.toUpperCase(ch));
                upperNext = false;
            } else {
                result.append(ch);
            }
        }
        return result.toString();
    }
}
