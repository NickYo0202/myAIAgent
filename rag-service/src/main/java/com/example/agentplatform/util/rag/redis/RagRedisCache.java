package com.example.agentplatform.util.rag.redis;

import com.example.agentplatform.domain.rag.Vector;

import com.example.agentplatform.controller.rag.*;
import com.example.agentplatform.service.rag.*;
import com.example.agentplatform.domain.rag.*;
import com.example.agentplatform.dao.rag.*;
import com.example.agentplatform.util.rag.bm25.*;
import com.example.agentplatform.util.rag.chunk.*;
import com.example.agentplatform.util.rag.embedding.*;
import com.example.agentplatform.util.rag.parser.*;
import com.example.agentplatform.util.rag.redis.*;
import com.example.agentplatform.util.rag.vector.*;

import com.example.agentplatform.common.redis.AgentRedisKeys;
import com.example.agentplatform.common.redis.AgentRedisProperties;
import com.example.agentplatform.common.redis.AgentRedisTtl;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;

import java.time.Duration;

import java.util.*;

@Component
public class RagRedisCache {
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final AgentRedisProperties properties;
    private final AgentRedisKeys keys;

    public RagRedisCache(ObjectProvider<StringRedisTemplate> redisTemplate, ObjectMapper objectMapper, AgentRedisProperties properties) {
        this.redisTemplate = redisTemplate.getIfAvailable();
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.keys = new AgentRedisKeys(properties.getEnv());
    }

    public Optional<Vector> getEmbedding(String model, String text) {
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

    public void putEmbedding(String model, String text, Vector vector) {
        if (!enabled() || vector == null) {
            return;
        }
        putJson(keys.embedding(model, text), vector.values(), properties.getRag().getEmbeddingCacheTtlSeconds());
    }

    public Optional<List<ChunkHit>> getRetrieve(String kbId, String query, int vectorTopN, int keywordTopN, int finalTopK) {
        return getRetrieve(kbId, query, vectorTopN, keywordTopN, finalTopK, RagRetrieveCacheConfig.legacyWeighted());
    }

    public Optional<List<ChunkHit>> getRetrieve(String kbId, String query, int vectorTopN, int keywordTopN, int finalTopK, RagRetrieveCacheConfig config) {
        if (!enabled()) {
            return Optional.empty();
        }
        try {
            String value = redisTemplate.opsForValue().get(retrieveKey(kbId, query, vectorTopN, keywordTopN, finalTopK, config));
            if (value == null || value.isBlank()) {
                return Optional.empty();
            }
            List<Map<String, Object>> rows = objectMapper.readValue(value, new TypeReference<>() {});
            return Optional.of(rows.stream().map(this::chunkHit).toList());
        } catch (Exception ignored) {
            return Optional.empty();
        }
    }

    public void putRetrieve(String kbId, String query, int vectorTopN, int keywordTopN, int finalTopK, List<ChunkHit> hits) {
        putRetrieve(kbId, query, vectorTopN, keywordTopN, finalTopK, hits, RagRetrieveCacheConfig.legacyWeighted());
    }

    public void putRetrieve(String kbId, String query, int vectorTopN, int keywordTopN, int finalTopK, List<ChunkHit> hits, RagRetrieveCacheConfig config) {
        if (!enabled()) {
            return;
        }
        putJson(retrieveKey(kbId, query, vectorTopN, keywordTopN, finalTopK, config), hits == null ? List.of() : hits, properties.getRag().getResultCacheTtlSeconds());
    }

    public void incrementKbVersion(String kbId) {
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

    public String generationScopedKb(String kbId, Collection<String> activeGenerationIds) {
        String generations = activeGenerationIds == null ? "" : activeGenerationIds.stream()
                .filter(Objects::nonNull)
                .filter(value -> !value.isBlank())
                .sorted()
                .reduce((left, right) -> left + "|" + right)
                .orElse("");
        return (kbId == null ? "default" : kbId) + ":generation:" + keys.hash(generations);
    }

    private String retrieveKey(String kbId, String query, int vectorTopN, int keywordTopN, int finalTopK) {
        return retrieveKey(kbId, query, vectorTopN, keywordTopN, finalTopK, RagRetrieveCacheConfig.legacyWeighted());
    }

    private String retrieveKey(String kbId, String query, int vectorTopN, int keywordTopN, int finalTopK, RagRetrieveCacheConfig config) {
        long version = kbVersion(kbId);
        RagRetrieveCacheConfig effective = config == null ? RagRetrieveCacheConfig.legacyWeighted() : config;
        String hash = keys.hash(String.join("|",
                query == null ? "" : query,
                String.valueOf(vectorTopN),
                String.valueOf(keywordTopN),
                String.valueOf(finalTopK),
                envOrDefault("RAG_EMBEDDING_MODEL", envOrDefault("BGE_MODEL", "local")),
                effective.fusionMode(),
                String.valueOf(effective.rrfK()),
                String.valueOf(effective.rerankerEnabled()),
                effective.rerankerModel()));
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
