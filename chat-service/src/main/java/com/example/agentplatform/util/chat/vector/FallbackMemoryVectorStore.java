package com.example.agentplatform.util.chat.vector;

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

public class FallbackMemoryVectorStore implements MemoryVectorStore {
    private final MemoryVectorStore primary;
    private final MemoryVectorStore fallback;

    public FallbackMemoryVectorStore(MemoryVectorStore primary, MemoryVectorStore fallback) {
        this.primary = primary;
        this.fallback = fallback;
    }

    @Override
    public String upsert(LongTermMemoryRecord memory, MemoryVector vector) {
        fallback.upsert(memory, vector);
        try {
            return primary.upsert(memory, vector);
        } catch (Exception ignored) {
            return String.valueOf(memory.id());
        }
    }

    @Override
    public List<MemoryVectorHit> search(String userId, String scopeType, String scopeId, MemoryVector vector, int topK) {
        try {
            List<MemoryVectorHit> hits = primary.search(userId, scopeType, scopeId, vector, topK);
            if (!hits.isEmpty()) {
                return hits;
            }
        } catch (Exception ignored) {
        }
        return fallback.search(userId, scopeType, scopeId, vector, topK);
    }

    @Override
    public void delete(long memoryId) {
        try {
            primary.delete(memoryId);
        } finally {
            fallback.delete(memoryId);
        }
    }
}
