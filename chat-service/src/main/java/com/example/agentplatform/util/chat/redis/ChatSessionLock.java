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

import com.example.agentplatform.common.redis.AgentRedisProperties;

import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@Component

public class ChatSessionLock {
    private static final DefaultRedisScript<Long> RELEASE_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class
    );
    private static final DefaultRedisScript<Long> REFRESH_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('expire', KEYS[1], ARGV[2]) else return 0 end",
            Long.class
    );

    private final RedissonClient redissonClient;
    private final StringRedisTemplate redisTemplate;
    private final AgentRedisProperties properties;
    private final ChatRedisCache redisCache;
    private final ConcurrentMap<String, String> localLeases = new ConcurrentHashMap<>();
    private final ScheduledExecutorService leaseRefresher = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "chat-session-lease-refresh");
        thread.setDaemon(true);
        return thread;
    });

    public ChatSessionLock(ObjectProvider<RedissonClient> redissonClient,
                           ObjectProvider<StringRedisTemplate> redisTemplate,
                           AgentRedisProperties properties,
                           ChatRedisCache redisCache) {
        this.redissonClient = redissonClient.getIfAvailable();
        this.redisTemplate = redisTemplate.getIfAvailable();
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

    public ChatSessionLease tryLease(String sessionId) {
        String key = redisCache.lockKey(sessionId);
        String token = UUID.randomUUID().toString();
        if (localLeases.putIfAbsent(key, token) != null) {
            return ChatSessionLease.conflicted();
        }
        if (properties.isEnabled() && redisTemplate != null) {
            try {
                Boolean acquired = redisTemplate.opsForValue().setIfAbsent(key, token, lockTtl());
                if (Boolean.FALSE.equals(acquired)) {
                    localLeases.remove(key, token);
                    return ChatSessionLease.conflicted();
                }
                if (Boolean.TRUE.equals(acquired)) {
                    return redisLease(key, token);
                }
            } catch (Exception ignored) {
            }
        }
        return ChatSessionLease.acquired(
                () -> {
                },
                () -> localLeases.remove(key, token)
        );
    }

    private ChatSessionLease redisLease(String key, String token) {
        AtomicBoolean closed = new AtomicBoolean(false);
        Runnable refresh = () -> {
            if (closed.get()) {
                return;
            }
            try {
                redisTemplate.execute(REFRESH_SCRIPT, List.of(key), token, Long.toString(lockTtl().toSeconds()));
            } catch (Exception ignored) {
            }
        };
        long refreshSeconds = Math.max(1, lockTtl().toSeconds() / 2);
        ScheduledFuture<?> future = leaseRefresher.scheduleAtFixedRate(refresh, refreshSeconds, refreshSeconds, TimeUnit.SECONDS);
        Runnable release = () -> {
            closed.set(true);
            future.cancel(false);
            try {
                redisTemplate.execute(RELEASE_SCRIPT, List.of(key), token);
            } catch (Exception ignored) {
            } finally {
                localLeases.remove(key, token);
            }
        };
        return ChatSessionLease.acquired(refresh, release);
    }

    private Duration lockTtl() {
        return Duration.ofSeconds(Math.max(1, properties.getSession().getLockTtlSeconds()));
    }
}
