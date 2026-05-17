package com.example.agentplatform.business.application.chat;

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

class MemoryTokenizer {
    private static final Pattern TOKEN = Pattern.compile("[\\p{IsHan}]|[A-Za-z0-9_]+");

    static List<String> tokens(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        Matcher matcher = TOKEN.matcher(text.toLowerCase(Locale.ROOT));
        List<String> result = new ArrayList<>();
        while (matcher.find()) {
            result.add(matcher.group());
        }
        return result;
    }
}

record LongTermMemoryRecord(
        long id,
        String userId,
        String memoryType,
        String content,
        String summary,
        String vectorId,
        String collectionName,
        double importanceScore,
        double confidenceScore,
        String status,
        String scopeType,
        String scopeId,
        String sourceSessionId,
        String sourceMessageId,
        String sourceType,
        int accessCount,
        Instant createTime,
        Instant updateTime
) {
    LongTermMemoryView view() {
        return new LongTermMemoryView(id, memoryType, content, summary, importanceScore, confidenceScore, status, scopeType, scopeId, sourceSessionId, accessCount, createTime, updateTime);
    }
}

record LongTermMemoryView(
        long memoryId,
        String memoryType,
        String content,
        String summary,
        double importanceScore,
        double confidenceScore,
        String status,
        String scopeType,
        String scopeId,
        String sourceSessionId,
        int accessCount,
        Instant createTime,
        Instant updateTime
) {
}

record LongTermMemoryHit(
        long memoryId,
        String memoryType,
        String content,
        String summary,
        double vectorScore,
        double importanceScore,
        double finalScore,
        Instant createTime
) {
}

record MemoryCandidate(
        boolean shouldSave,
        String memoryType,
        String content,
        String summary,
        double importanceScore,
        double confidenceScore,
        Instant expireTime,
        String sourceSessionId,
        String sourceMessageId,
        String sourceType,
        String metadata
) {
    MemoryCandidate withSource(String sessionId, String messageId, String sourceType) {
        return new MemoryCandidate(shouldSave, memoryType, content, summary, importanceScore, confidenceScore, expireTime, sessionId, messageId, sourceType, metadata);
    }
}

record MemoryVector(double[] values) {
}

record MemoryVectorHit(long memoryId, double score) {
}

record LocalMemoryVector(LongTermMemoryRecord memory, MemoryVector vector) {
}

record MemorySetting(String userId, boolean enableWrite, boolean enableRecall) {
}

record MemorySettingRequest(Boolean enableMemoryWrite, Boolean enableMemoryRecall) {
}

record MemoryClearResult(int deletedCount) {
}

