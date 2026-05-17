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

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import io.milvus.v2.client.ConnectConfig;
import io.milvus.v2.client.MilvusClientV2;
import io.milvus.v2.common.DataType;
import io.milvus.v2.common.IndexParam;
import io.milvus.v2.service.collection.request.AddFieldReq;
import io.milvus.v2.service.collection.request.CreateCollectionReq;
import io.milvus.v2.service.collection.request.HasCollectionReq;
import io.milvus.v2.service.collection.request.LoadCollectionReq;
import io.milvus.v2.service.vector.request.DeleteReq;
import io.milvus.v2.service.vector.request.InsertReq;
import io.milvus.v2.service.vector.request.SearchReq;
import io.milvus.v2.service.vector.request.data.FloatVec;
import io.milvus.v2.service.vector.response.SearchResp;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class LongTermMemoryRepository {
    private final LongTermMemoryMapper mapper;

    public LongTermMemoryRepository(LongTermMemoryMapper mapper) {
        this.mapper = mapper;
    }

    public void initializeSchema() {
        mapper.createMemoryTable();
        mapper.createMemoryLogTable();
        mapper.createMemorySettingTable();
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

    public List<LongTermMemoryRecord> findActiveByIds(String userId, List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        return mapper.findActiveByIds(userId, ids).stream().map(this::record).toList();
    }

    public void markActive(long id, String vectorId, String collectionName) {
        mapper.markActive(id, vectorId, collectionName, Timestamp.from(Instant.now()));
    }

    public boolean markDeleted(String userId, long id) {
        return mapper.markDeleted(userId, id, Timestamp.from(Instant.now())) > 0;
    }

    public int clear(String userId) {
        return mapper.clear(userId, Timestamp.from(Instant.now()));
    }

    public void touch(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return;
        }
        Timestamp now = Timestamp.from(Instant.now());
        mapper.touch(ids, now, now);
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
                instantColumn(row, "create_time"),
                instantColumn(row, "update_time")
        );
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
        Object value = columnValue(row, column);
        if (value instanceof Timestamp timestamp) {
            return timestamp.toInstant();
        }
        if (value instanceof java.util.Date date) {
            return date.toInstant();
        }
        try {
            return Instant.parse(String.valueOf(value));
        } catch (Exception ignored) {
            return Instant.now();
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
