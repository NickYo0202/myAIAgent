package com.example.agentplatform.business.application.chat;

import com.example.agentplatform.common.redis.AgentRedisKeys;
import com.example.agentplatform.common.redis.AgentRedisProperties;
import com.example.agentplatform.common.redis.AgentRedisTtl;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

@Component
class ChatRedisCache {
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final AgentRedisProperties properties;
    private final AgentRedisKeys keys;

    ChatRedisCache(ObjectProvider<StringRedisTemplate> redisTemplate, ObjectMapper objectMapper, AgentRedisProperties properties) {
        this.redisTemplate = redisTemplate.getIfAvailable();
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.keys = new AgentRedisKeys(properties.getEnv());
    }

    void saveSession(ChatSession session, List<ChatMessage> recentMessages) {
        if (!enabled() || session == null) {
            return;
        }
        putJson(keys.chatRecent(session.id()), recentMessages, properties.getSession().getRecentMessageTtlSeconds());
        putJson(keys.chatState(session.id()), Map.of("status", "IDLE", "updateTime", session.updateTime().toString()), properties.getSession().getStateTtlSeconds());
        long summaryTtl = session.summary() == null || session.summary().isBlank()
                ? properties.getSession().getSummaryNullTtlSeconds()
                : properties.getSession().getSummaryTtlSeconds();
        putString(keys.chatSummary(session.id()), session.summary() == null ? "" : session.summary(), summaryTtl);
    }

    void markGenerating(String sessionId) {
        if (!enabled()) {
            return;
        }
        putJson(keys.chatState(sessionId), Map.of("status", "GENERATING"), properties.getSession().getStateTtlSeconds());
    }

    Optional<Map<String, Object>> state(String sessionId) {
        if (!enabled()) {
            return Optional.empty();
        }
        try {
            String value = redisTemplate.opsForValue().get(keys.chatState(sessionId));
            if (value == null || value.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(objectMapper.readValue(value, new TypeReference<>() {}));
        } catch (Exception ignored) {
            return Optional.empty();
        }
    }

    String lockKey(String sessionId) {
        return keys.chatLock(sessionId);
    }

    boolean enabled() {
        return properties.isEnabled() && redisTemplate != null;
    }

    private void putJson(String key, Object value, long ttlSeconds) {
        try {
            putString(key, objectMapper.writeValueAsString(value), ttlSeconds);
        } catch (Exception ignored) {
        }
    }

    private void putString(String key, String value, long ttlSeconds) {
        try {
            if (value.getBytes(StandardCharsets.UTF_8).length > properties.getMaxValueBytes()) {
                return;
            }
            Duration ttl = AgentRedisTtl.ttl(ttlSeconds, properties.getTtlJitterRatio());
            if (ttl.isZero()) {
                redisTemplate.opsForValue().set(key, value);
            } else {
                redisTemplate.opsForValue().set(key, value, ttl);
            }
        } catch (Exception ignored) {
        }
    }
}

@Component
class MemoryRedisCache {
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final AgentRedisProperties properties;
    private final AgentRedisKeys keys;

    MemoryRedisCache(ObjectProvider<StringRedisTemplate> redisTemplate, ObjectMapper objectMapper, AgentRedisProperties properties) {
        this.redisTemplate = redisTemplate.getIfAvailable();
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.keys = new AgentRedisKeys(properties.getEnv());
    }

    Optional<List<LongTermMemoryHit>> get(String userId, String query, int topK, double minScore, String scopeType, String scopeId) {
        if (!enabled()) {
            return Optional.empty();
        }
        try {
            String value = redisTemplate.opsForValue().get(searchKey(userId, query, topK, minScore, scopeType, scopeId));
            if (value == null || value.isBlank()) {
                return Optional.empty();
            }
            List<Map<String, Object>> rows = objectMapper.readValue(value, new TypeReference<>() {});
            return Optional.of(rows.stream().map(this::hit).toList());
        } catch (Exception ignored) {
            return Optional.empty();
        }
    }

    void put(String userId, String query, int topK, double minScore, String scopeType, String scopeId, List<LongTermMemoryHit> hits) {
        if (!enabled()) {
            return;
        }
        try {
            String value = objectMapper.writeValueAsString(hits == null ? List.of() : hits);
            if (value.getBytes(StandardCharsets.UTF_8).length > properties.getMaxValueBytes()) {
                return;
            }
            Duration ttl = AgentRedisTtl.ttl(properties.getMemory().getSearchCacheTtlSeconds(), properties.getTtlJitterRatio());
            redisTemplate.opsForValue().set(searchKey(userId, query, topK, minScore, scopeType, scopeId), value, ttl);
        } catch (Exception ignored) {
        }
    }

    void incrementVersion(String userId) {
        if (!enabled()) {
            return;
        }
        try {
            String key = keys.memoryVersion(userId);
            redisTemplate.opsForValue().increment(key);
            Duration ttl = AgentRedisTtl.ttl(properties.getVersion().getKeyTtlSeconds(), properties.getTtlJitterRatio());
            if (!ttl.isZero()) {
                redisTemplate.expire(key, ttl);
            }
        } catch (Exception ignored) {
        }
    }

    private String searchKey(String userId, String query, int topK, double minScore, String scopeType, String scopeId) {
        long version = version(userId);
        String hash = keys.hash(String.join("|", nullToEmpty(query), String.valueOf(topK), String.valueOf(minScore), nullToEmpty(scopeType), nullToEmpty(scopeId)));
        return keys.memorySearch(userId, version, hash);
    }

    private long version(String userId) {
        try {
            String value = redisTemplate.opsForValue().get(keys.memoryVersion(userId));
            if (value == null || value.isBlank()) {
                redisTemplate.opsForValue().setIfAbsent(keys.memoryVersion(userId), "1");
                return 1;
            }
            return Long.parseLong(value);
        } catch (Exception ignored) {
            return 1;
        }
    }

    private boolean enabled() {
        return properties.isEnabled() && redisTemplate != null;
    }

    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private LongTermMemoryHit hit(Map<String, Object> row) {
        return new LongTermMemoryHit(
                longValue(row.get("memoryId")),
                stringValue(row.get("memoryType")),
                stringValue(row.get("content")),
                stringValue(row.get("summary")),
                doubleValue(row.get("vectorScore")),
                doubleValue(row.get("importanceScore")),
                doubleValue(row.get("finalScore")),
                instantValue(row.get("createTime"))
        );
    }

    private String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private long longValue(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return Long.parseLong(String.valueOf(value));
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

    private java.time.Instant instantValue(Object value) {
        try {
            return java.time.Instant.parse(String.valueOf(value));
        } catch (Exception ignored) {
            return java.time.Instant.now();
        }
    }
}

@Component
class ChatSessionLock {
    private final RedissonClient redissonClient;
    private final AgentRedisProperties properties;
    private final ChatRedisCache redisCache;

    ChatSessionLock(ObjectProvider<RedissonClient> redissonClient, AgentRedisProperties properties, ChatRedisCache redisCache) {
        this.redissonClient = redissonClient.getIfAvailable();
        this.properties = properties;
        this.redisCache = redisCache;
    }

    ChatLockAttempt tryLock(String sessionId) {
        if (!properties.isEnabled() || redissonClient == null) {
            return ChatLockAttempt.unlocked();
        }
        try {
            RLock lock = redissonClient.getLock(redisCache.lockKey(sessionId));
            boolean locked = lock.tryLock(0, Math.max(1, properties.getSession().getLockTtlSeconds()), TimeUnit.SECONDS);
            return locked ? ChatLockAttempt.locked(lock) : ChatLockAttempt.conflicted();
        } catch (Exception ignored) {
            return ChatLockAttempt.unlocked();
        }
    }
}

record ChatLockAttempt(Optional<RLock> lock, boolean conflict) {
    static ChatLockAttempt locked(RLock lock) {
        return new ChatLockAttempt(Optional.of(lock), false);
    }

    static ChatLockAttempt conflicted() {
        return new ChatLockAttempt(Optional.empty(), true);
    }

    static ChatLockAttempt unlocked() {
        return new ChatLockAttempt(Optional.empty(), false);
    }
}
