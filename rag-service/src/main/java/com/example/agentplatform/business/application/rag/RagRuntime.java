package com.example.agentplatform.business.application.rag;

import com.example.agentplatform.common.web.ApiResponse;
import com.example.agentplatform.common.redis.AgentRedisKeys;
import com.example.agentplatform.common.redis.AgentRedisProperties;
import com.example.agentplatform.common.redis.AgentRedisTtl;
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
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.annotation.Bean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.text.BreakIterator;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

class RagRuntime {
    private final KnowledgeBase knowledgeBase;
    private final String answerMode;

    private RagRuntime(KnowledgeBase knowledgeBase, String answerMode) {
        this.knowledgeBase = knowledgeBase;
        this.answerMode = answerMode == null || answerMode.isBlank() ? "llm" : answerMode.trim();
    }

    static RagRuntime fromEnv(RagMapper ragMapper, String answerMode, RagRedisCache redisCache) {
        EmbeddingModel localEmbedding = new LocalEmbeddingModel();
        EmbeddingModel embeddingModel = "bge".equalsIgnoreCase(envOrDefault("RAG_EMBEDDING_PROVIDER", "local"))
                ? new FallbackEmbeddingModel(new BgeEmbeddingModel(), localEmbedding)
                : localEmbedding;
        embeddingModel = new CachedEmbeddingModel(embeddingModel, redisCache, envOrDefault("RAG_EMBEDDING_MODEL", envOrDefault("BGE_MODEL", "local")));
        InMemoryVectorStore fallbackStore = new InMemoryVectorStore(new SimpleReranker());
        VectorStore vectorStore = "milvus".equalsIgnoreCase(envOrDefault("RAG_VECTOR_STORE", "local"))
                ? new FallbackVectorStore(new MilvusVectorStore(embeddingModel.dimensions()), fallbackStore)
                : fallbackStore;
        return new RagRuntime(new KnowledgeBase(
                new Chunker(),
                embeddingModel,
                vectorStore,
                DocumentCatalog.fromEnv(ragMapper),
                ChunkCatalog.fromEnv(ragMapper),
                EvalCatalog.fromEnv(ragMapper),
                intEnvOrDefault("RAG_CHUNK_SIZE", 512),
                intEnvOrDefault("RAG_CHUNK_OVERLAP", 80),
                doubleEnvOrDefault("RAG_HYBRID_DENSE_WEIGHT", 0.65),
                doubleEnvOrDefault("RAG_HYBRID_BM25_WEIGHT", 0.35),
                doubleEnvOrDefault("RAG_MIN_SCORE", 0.65),
                redisCache
        ), answerMode);
    }

    KnowledgeBase knowledgeBase() {
        return knowledgeBase;
    }

    String answerMode() {
        return answerMode;
    }

    private static String envOrDefault(String name, String fallback) {
        String value = Optional.ofNullable(System.getenv(name)).orElse("").trim();
        return value.isBlank() ? fallback : value;
    }

    private static int intEnvOrDefault(String name, int fallback) {
        String value = Optional.ofNullable(System.getenv(name)).orElse("").trim();
        if (value.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException exception) {
            return fallback;
        }
    }

    private static double doubleEnvOrDefault(String name, double fallback) {
        String value = Optional.ofNullable(System.getenv(name)).orElse("").trim();
        if (value.isBlank()) {
            return fallback;
        }
        try {
            return Double.parseDouble(value);
        } catch (NumberFormatException exception) {
            return fallback;
        }
    }
}

@Component
class RagRedisCache {
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final AgentRedisProperties properties;
    private final AgentRedisKeys keys;

    RagRedisCache(ObjectProvider<StringRedisTemplate> redisTemplate, ObjectMapper objectMapper, AgentRedisProperties properties) {
        this.redisTemplate = redisTemplate.getIfAvailable();
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.keys = new AgentRedisKeys(properties.getEnv());
    }

    Optional<Vector> getEmbedding(String model, String text) {
        if (!enabled()) {
            return Optional.empty();
        }
        try {
            String value = redisTemplate.opsForValue().get(keys.embedding(model, text));
            if (value == null || value.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(new Vector(objectMapper.readValue(value, double[].class)));
        } catch (Exception ignored) {
            return Optional.empty();
        }
    }

    void putEmbedding(String model, String text, Vector vector) {
        if (!enabled() || vector == null) {
            return;
        }
        putJson(keys.embedding(model, text), vector.values(), properties.getRag().getEmbeddingCacheTtlSeconds());
    }

    Optional<List<ChunkHit>> getRetrieve(String kbId, String query, int vectorTopN, int keywordTopN, int finalTopK) {
        if (!enabled()) {
            return Optional.empty();
        }
        try {
            String value = redisTemplate.opsForValue().get(retrieveKey(kbId, query, vectorTopN, keywordTopN, finalTopK));
            if (value == null || value.isBlank()) {
                return Optional.empty();
            }
            List<Map<String, Object>> rows = objectMapper.readValue(value, new TypeReference<>() {});
            return Optional.of(rows.stream().map(this::chunkHit).toList());
        } catch (Exception ignored) {
            return Optional.empty();
        }
    }

    void putRetrieve(String kbId, String query, int vectorTopN, int keywordTopN, int finalTopK, List<ChunkHit> hits) {
        if (!enabled()) {
            return;
        }
        putJson(retrieveKey(kbId, query, vectorTopN, keywordTopN, finalTopK), hits == null ? List.of() : hits, properties.getRag().getResultCacheTtlSeconds());
    }

    void incrementKbVersion(String kbId) {
        if (!enabled()) {
            return;
        }
        try {
            // 上传或删除文档后只递增版本号，让旧检索缓存自然失效，不需要扫描删除所有 Redis key。
            String key = keys.kbVersion(kbId);
            redisTemplate.opsForValue().increment(key);
            Duration ttl = AgentRedisTtl.ttl(properties.getVersion().getKeyTtlSeconds(), properties.getTtlJitterRatio());
            if (!ttl.isZero()) {
                redisTemplate.expire(key, ttl);
            }
        } catch (Exception ignored) {
        }
    }

    private String retrieveKey(String kbId, String query, int vectorTopN, int keywordTopN, int finalTopK) {
        long version = kbVersion(kbId);
        String hash = keys.hash(String.join("|", query == null ? "" : query, String.valueOf(vectorTopN), String.valueOf(keywordTopN), String.valueOf(finalTopK), envOrDefault("RAG_EMBEDDING_MODEL", envOrDefault("BGE_MODEL", "local"))));
        return keys.ragResult(kbId, version, hash);
    }

    private long kbVersion(String kbId) {
        try {
            String key = keys.kbVersion(kbId);
            String value = redisTemplate.opsForValue().get(key);
            if (value == null || value.isBlank()) {
                redisTemplate.opsForValue().setIfAbsent(key, "1");
                return 1;
            }
            return Long.parseLong(value);
        } catch (Exception ignored) {
            return 1;
        }
    }

    private void putJson(String key, Object value, long ttlSeconds) {
        try {
            String json = objectMapper.writeValueAsString(value);
            if (json.getBytes(StandardCharsets.UTF_8).length > properties.getMaxValueBytes()) {
                return;
            }
            Duration ttl = AgentRedisTtl.ttl(ttlSeconds, properties.getTtlJitterRatio());
            if (ttl.isZero()) {
                redisTemplate.opsForValue().set(key, json);
            } else {
                redisTemplate.opsForValue().set(key, json, ttl);
            }
        } catch (Exception ignored) {
        }
    }

    private ChunkHit chunkHit(Map<String, Object> row) {
        return new ChunkHit(
                stringValue(row.get("chunkId")),
                stringValue(row.get("docId")),
                stringValue(row.get("kbId")),
                stringValue(row.get("content")),
                stringValue(row.get("source")),
                stringValue(row.get("section")),
                intValue(row.get("page")),
                intValue(row.get("chunkIndex")),
                doubleValue(row.get("vectorScore")),
                doubleValue(row.get("keywordScore")),
                doubleValue(row.get("rerankScore"))
        );
    }

    private String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private int intValue(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value));
        } catch (Exception ignored) {
            return 0;
        }
    }

    private double doubleValue(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        try {
            return Double.parseDouble(String.valueOf(value));
        } catch (Exception ignored) {
            return 0;
        }
    }

    private boolean enabled() {
        return properties.isEnabled() && redisTemplate != null;
    }

    private String envOrDefault(String name, String fallback) {
        String value = Optional.ofNullable(System.getenv(name)).orElse("").trim();
        return value.isBlank() ? fallback : value;
    }
}

class CachedEmbeddingModel implements EmbeddingModel {
    private final EmbeddingModel delegate;
    private final RagRedisCache cache;
    private final String modelName;

    CachedEmbeddingModel(EmbeddingModel delegate, RagRedisCache cache, String modelName) {
        this.delegate = delegate;
        this.cache = cache;
        this.modelName = modelName == null || modelName.isBlank() ? "local" : modelName;
    }

    @Override
    public Vector embed(String text) {
        Optional<Vector> cached = cache.getEmbedding(modelName, text);
        if (cached.isPresent()) {
            return cached.get();
        }
        Vector vector = delegate.embed(text);
        cache.putEmbedding(modelName, text, vector);
        return vector;
    }

    @Override
    public int dimensions() {
        return delegate.dimensions();
    }
}
