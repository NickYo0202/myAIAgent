package com.example.agentplatform.util.chat.redis;

import com.example.agentplatform.controller.chat.*;
import com.example.agentplatform.service.chat.*;
import com.example.agentplatform.domain.chat.*;
import com.example.agentplatform.dao.chat.*;
import com.example.agentplatform.util.chat.*;
import com.example.agentplatform.util.chat.client.*;
import com.example.agentplatform.util.chat.embedding.*;
import com.example.agentplatform.util.chat.redis.*;
import com.example.agentplatform.util.chat.vector.*;

import com.example.agentplatform.common.redis.AgentRedisKeys;
import com.example.agentplatform.common.redis.AgentRedisProperties;
import com.example.agentplatform.common.redis.AgentRedisTtl;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;

@Component

public class ChatRedisCache {
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final AgentRedisProperties properties;
    private final AgentRedisKeys keys;

    public ChatRedisCache(ObjectProvider<StringRedisTemplate> redisTemplate, ObjectMapper objectMapper, AgentRedisProperties properties) {
        this.redisTemplate = redisTemplate.getIfAvailable();
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.keys = new AgentRedisKeys(properties.getEnv());
    }

    public void saveSession(ChatSession session) {
        if (!enabled() || session == null) {
            return;
        }
        putJson(keys.chatState(session.id()), Map.of("status", "IDLE", "updateTime", session.updateTime().toString()), properties.getSession().getStateTtlSeconds());
        long summaryTtl = session.summary() == null || session.summary().isBlank()
                ? properties.getSession().getSummaryNullTtlSeconds()
                : properties.getSession().getSummaryTtlSeconds();
        putString(keys.chatSummary(session.id()), session.summary() == null ? "" : session.summary(), summaryTtl);
    }

    public void markGenerating(String sessionId) {
        if (!enabled()) {
            return;
        }
        putJson(keys.chatState(sessionId), Map.of("status", "GENERATING"), properties.getSession().getStateTtlSeconds());
    }

    public void markIdle(String sessionId) {
        if (!enabled()) {
            return;
        }
        putJson(keys.chatState(sessionId), Map.of("status", "IDLE", "updateTime", java.time.Instant.now().toString()),
                properties.getSession().getStateTtlSeconds());
    }

    public Optional<Map<String, Object>> state(String sessionId) {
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

    public String lockKey(String sessionId) {
        return keys.chatLock(sessionId);
    }

    public boolean enabled() {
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
