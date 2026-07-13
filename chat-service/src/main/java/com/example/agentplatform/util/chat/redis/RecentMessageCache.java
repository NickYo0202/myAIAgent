package com.example.agentplatform.util.chat.redis;

import com.example.agentplatform.common.redis.AgentRedisKeys;
import com.example.agentplatform.common.redis.AgentRedisProperties;
import com.example.agentplatform.common.redis.AgentRedisTtl;
import com.example.agentplatform.domain.chat.ChatMessage;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

@Component
public class RecentMessageCache {
    private static final int MAX_RECENT_MESSAGES = 20;
    private static final Logger log = LoggerFactory.getLogger(RecentMessageCache.class);

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final AgentRedisProperties properties;
    private final AgentRedisKeys keys;

    public RecentMessageCache(ObjectProvider<StringRedisTemplate> redisTemplate, ObjectMapper objectMapper,
                              AgentRedisProperties properties) {
        this.redisTemplate = redisTemplate.getIfAvailable();
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.keys = new AgentRedisKeys(properties.getEnv());
    }

    public List<ChatMessage> getOrLoad(String sessionId, long expectedTailSequence,
                                       Supplier<List<ChatMessage>> mysqlLoader) {
        if (!enabled()) {
            return limited(mysqlLoader.get());
        }
        try {
            String cachedTail = redisTemplate.opsForValue().get(keys.chatRecentTail(sessionId));
            if (Long.toString(expectedTailSequence).equals(cachedTail)) {
                List<String> rows = redisTemplate.opsForList().range(keys.chatRecent(sessionId), 0, -1);
                if (rows != null) {
                    List<ChatMessage> cached = new ArrayList<>();
                    for (String row : rows) {
                        cached.add(objectMapper.readValue(row, ChatMessage.class));
                    }
                    if ((expectedTailSequence == 0 && cached.isEmpty())
                            || (!cached.isEmpty()
                            && cached.get(cached.size() - 1).sequenceNo() == expectedTailSequence)) {
                        return cached;
                    }
                }
            }
        } catch (Exception exception) {
            log.warn("chat_recent_cache_fallback sessionId={} expectedTail={}",
                    sessionId, expectedTailSequence, exception);
        }
        List<ChatMessage> loaded = limited(mysqlLoader.get());
        rebuild(sessionId, expectedTailSequence, loaded);
        return loaded;
    }

    public void append(String sessionId, ChatMessage message) {
        if (!enabled() || message == null) {
            return;
        }
        try {
            String recentKey = keys.chatRecent(sessionId);
            String tailKey = keys.chatRecentTail(sessionId);
            Duration ttl = AgentRedisTtl.ttl(properties.getSession().getRecentMessageTtlSeconds(),
                    properties.getTtlJitterRatio());
            redisTemplate.opsForList().rightPush(recentKey, json(message));
            redisTemplate.opsForList().trim(recentKey, -MAX_RECENT_MESSAGES, -1);
            redisTemplate.expire(recentKey, ttl);
            redisTemplate.opsForValue().set(tailKey, Long.toString(message.sequenceNo()), ttl);
        } catch (Exception ignored) {
            // A later read compares the tail sequence with MySQL and repairs a partial cache write.
        }
    }

    public void invalidate(String sessionId) {
        if (!enabled()) {
            return;
        }
        try {
            redisTemplate.delete(List.of(keys.chatRecent(sessionId), keys.chatRecentTail(sessionId)));
        } catch (Exception ignored) {
            // The next read validates against MySQL and rebuilds the cache.
        }
    }

    private void rebuild(String sessionId, long expectedTailSequence, List<ChatMessage> messages) {
        try {
            String recentKey = keys.chatRecent(sessionId);
            String tailKey = keys.chatRecentTail(sessionId);
            redisTemplate.delete(List.of(recentKey, tailKey));
            Duration ttl = AgentRedisTtl.ttl(properties.getSession().getRecentMessageTtlSeconds(),
                    properties.getTtlJitterRatio());
            if (!messages.isEmpty()) {
                List<String> rows = messages.stream().map(this::json).toList();
                redisTemplate.opsForList().rightPushAll(recentKey, rows);
                redisTemplate.opsForList().trim(recentKey, -MAX_RECENT_MESSAGES, -1);
                redisTemplate.expire(recentKey, ttl);
            }
            redisTemplate.opsForValue().set(tailKey, Long.toString(expectedTailSequence), ttl);
        } catch (Exception ignored) {
            // Cache rebuild is best effort.
        }
    }

    private List<ChatMessage> limited(List<ChatMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return List.of();
        }
        int from = Math.max(0, messages.size() - MAX_RECENT_MESSAGES);
        return List.copyOf(messages.subList(from, messages.size()));
    }

    private String json(ChatMessage message) {
        try {
            return objectMapper.writeValueAsString(message);
        } catch (Exception exception) {
            throw new IllegalArgumentException("failed to serialize chat message", exception);
        }
    }

    private boolean enabled() {
        return properties.isEnabled() && redisTemplate != null;
    }
}
