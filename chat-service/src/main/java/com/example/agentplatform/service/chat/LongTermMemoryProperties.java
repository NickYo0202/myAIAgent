package com.example.agentplatform.service.chat;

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

@Component

public class LongTermMemoryProperties {
    private final boolean enabled;
    private final String defaultUserId;
    private final String defaultScopeType;
    private final String defaultScopeId;
    private final int topK;
    private final double minScore;
    private final double duplicateScore;
    private final int maxTokens;
    private final String collectionName;
    private final String embeddingProvider;
    private final String embeddingBaseUrl;
    private final String embeddingApiKey;
    private final String embeddingModel;
    private final int embeddingDimensions;
    private final String milvusUri;
    private final String milvusToken;

    public LongTermMemoryProperties(
            @Value("${agent.memory.enabled:true}") boolean enabled,
            @Value("${agent.memory.default-user-id:dev-user}") String defaultUserId,
            @Value("${agent.memory.default-scope-type:USER}") String defaultScopeType,
            @Value("${agent.memory.default-scope-id:default}") String defaultScopeId,
            @Value("${agent.memory.top-k:5}") int topK,
            @Value("${agent.memory.min-score:0.70}") double minScore,
            @Value("${agent.memory.duplicate-score:0.92}") double duplicateScore,
            @Value("${agent.memory.max-tokens:1000}") int maxTokens,
            @Value("${agent.memory.collection-name:user_memory_vector}") String collectionName,
            @Value("${agent.memory.embedding.provider:bge}") String embeddingProvider,
            @Value("${agent.memory.embedding.base-url:http://bge-service/v1}") String embeddingBaseUrl,
            @Value("${agent.memory.embedding.api-key:}") String embeddingApiKey,
            @Value("${agent.memory.embedding.model:bge-small-zh-v1.5}") String embeddingModel,
            @Value("${agent.memory.embedding.dimensions:512}") int embeddingDimensions,
            @Value("${agent.memory.milvus.uri:http://milvus:19530}") String milvusUri,
            @Value("${agent.memory.milvus.token:}") String milvusToken
    ) {
        this.enabled = enabled;
        this.defaultUserId = defaultUserId;
        this.defaultScopeType = defaultScopeType;
        this.defaultScopeId = defaultScopeId;
        this.topK = topK;
        this.minScore = minScore;
        this.duplicateScore = duplicateScore;
        this.maxTokens = maxTokens;
        this.collectionName = collectionName;
        this.embeddingProvider = embeddingProvider;
        this.embeddingBaseUrl = embeddingBaseUrl;
        this.embeddingApiKey = embeddingApiKey;
        this.embeddingModel = embeddingModel;
        this.embeddingDimensions = embeddingDimensions;
        this.milvusUri = milvusUri;
        this.milvusToken = milvusToken;
    }

    public boolean enabled() { return enabled; }
    public String defaultUserId() { return defaultUserId; }
    public String defaultScopeType() { return defaultScopeType; }
    public String defaultScopeId() { return defaultScopeId; }
    public int topK() { return topK; }
    public double minScore() { return minScore; }
    public double duplicateScore() { return duplicateScore; }
    public int maxTokens() { return maxTokens; }
    public String collectionName() { return collectionName; }
    public String embeddingProvider() { return embeddingProvider; }
    public String embeddingBaseUrl() { return embeddingBaseUrl; }
    public String embeddingApiKey() { return embeddingApiKey; }
    public String embeddingModel() { return embeddingModel; }
    public int embeddingDimensions() { return embeddingDimensions; }
    public String milvusUri() { return milvusUri; }
    public String milvusToken() { return milvusToken; }
}
