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

public class ChatSessionLock {
    private final RedissonClient redissonClient;
    private final AgentRedisProperties properties;
    private final ChatRedisCache redisCache;

    public ChatSessionLock(ObjectProvider<RedissonClient> redissonClient, AgentRedisProperties properties, ChatRedisCache redisCache) {
        this.redissonClient = redissonClient.getIfAvailable();
        this.properties = properties;
        this.redisCache = redisCache;
    }

    public ChatLockAttempt tryLock(String sessionId) {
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
