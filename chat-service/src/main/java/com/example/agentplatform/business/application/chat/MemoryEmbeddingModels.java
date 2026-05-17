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

interface MemoryEmbeddingModel {
    MemoryVector embed(String text);

    int dimensions();
}

class BgeMemoryEmbeddingModel implements MemoryEmbeddingModel {
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final LongTermMemoryProperties properties;

    BgeMemoryEmbeddingModel(LongTermMemoryProperties properties) {
        this.properties = properties;
    }

    @Override
    public MemoryVector embed(String text) {
        if (properties.embeddingBaseUrl().isBlank()) {
            throw new IllegalStateException("BGE_BASE_URL 未配置");
        }
        Map<String, Object> body = Map.of("model", properties.embeddingModel(), "input", text == null ? "" : text);
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(normalizeBaseUrl(properties.embeddingBaseUrl()) + "/embeddings"))
                    .timeout(Duration.ofSeconds(30))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)));
            if (!properties.embeddingApiKey().isBlank()) {
                builder.header("Authorization", "Bearer " + properties.embeddingApiKey());
            }
            HttpResponse<String> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("BGE embedding 请求失败：HTTP " + response.statusCode());
            }
            Map<String, Object> payload = objectMapper.readValue(response.body(), new TypeReference<>() {});
            Object data = payload.get("data");
            if (data instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof Map<?, ?> first && first.get("embedding") instanceof List<?> values) {
                double[] vector = new double[values.size()];
                for (int i = 0; i < values.size(); i++) {
                    vector[i] = ((Number) values.get(i)).doubleValue();
                }
                return new MemoryVector(vector);
            }
            throw new IllegalStateException("BGE embedding 响应格式不正确");
        } catch (Exception exception) {
            throw new IllegalStateException(exception.getMessage(), exception);
        }
    }

    @Override
    public int dimensions() {
        return properties.embeddingDimensions();
    }

    private String normalizeBaseUrl(String value) {
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }
}

class LocalMemoryEmbeddingModel implements MemoryEmbeddingModel {
    private final int dimensions;

    LocalMemoryEmbeddingModel(int dimensions) {
        this.dimensions = dimensions;
    }

    @Override
    public MemoryVector embed(String text) {
        double[] vector = new double[dimensions];
        for (String token : MemoryTokenizer.tokens(text)) {
            int hash = token.hashCode();
            vector[Math.floorMod(hash, dimensions)] += hash >= 0 ? 1.0 : -1.0;
        }
        return new MemoryVector(vector);
    }

    @Override
    public int dimensions() {
        return dimensions;
    }
}

class FallbackMemoryEmbeddingModel implements MemoryEmbeddingModel {
    private final MemoryEmbeddingModel primary;
    private final MemoryEmbeddingModel fallback;

    FallbackMemoryEmbeddingModel(MemoryEmbeddingModel primary, MemoryEmbeddingModel fallback) {
        this.primary = primary;
        this.fallback = fallback;
    }

    @Override
    public MemoryVector embed(String text) {
        try {
            return primary.embed(text);
        } catch (Exception ignored) {
            return fallback.embed(text);
        }
    }

    @Override
    public int dimensions() {
        return primary.dimensions();
    }
}

