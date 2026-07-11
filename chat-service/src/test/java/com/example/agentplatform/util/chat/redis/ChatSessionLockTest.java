package com.example.agentplatform.util.chat.redis;

import com.example.agentplatform.common.redis.AgentRedisProperties;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ChatSessionLockTest {
    @Test
    void localLeaseBlocksUntilReleasedWhenRedisUnavailable() {
        ChatSessionLock lock = lockWithoutRedis();

        ChatSessionLease first = lock.tryLease("session-a");
        ChatSessionLease second = lock.tryLease("session-a");

        assertFalse(first.conflict());
        assertTrue(second.conflict());

        first.release();

        ChatSessionLease third = lock.tryLease("session-a");
        assertFalse(third.conflict());
        third.release();
    }

    @Test
    void localLeaseReleaseIsIdempotent() {
        ChatSessionLock lock = lockWithoutRedis();
        ChatSessionLease lease = lock.tryLease("session-a");

        lease.release();
        lease.release();

        assertFalse(lock.tryLease("session-a").conflict());
    }

    @Test
    void redisLeaseAlsoBlocksLocalFallbackWhenRedisLaterFails() {
        ObjectProvider<RedissonClient> redissonProvider = mock(ObjectProvider.class);
        ObjectProvider<StringRedisTemplate> redisProvider = mock(ObjectProvider.class);
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redissonProvider.getIfAvailable()).thenReturn(null);
        when(redisProvider.getIfAvailable()).thenReturn(redisTemplate);
        when(redisTemplate.opsForValue()).thenReturn(values);
        when(values.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenReturn(true)
                .thenThrow(new IllegalStateException("redis down"));
        ChatRedisCache redisCache = mock(ChatRedisCache.class);
        when(redisCache.lockKey("session-a")).thenReturn("chat:lock:session-a");
        ChatSessionLock lock = new ChatSessionLock(redissonProvider, redisProvider, new AgentRedisProperties(), redisCache);

        ChatSessionLease first = lock.tryLease("session-a");
        ChatSessionLease second = lock.tryLease("session-a");

        assertFalse(first.conflict());
        assertTrue(second.conflict());

        first.release();
        assertFalse(lock.tryLease("session-a").conflict());
    }

    private ChatSessionLock lockWithoutRedis() {
        ObjectProvider<RedissonClient> redissonProvider = mock(ObjectProvider.class);
        ObjectProvider<StringRedisTemplate> redisProvider = mock(ObjectProvider.class);
        when(redissonProvider.getIfAvailable()).thenReturn(null);
        when(redisProvider.getIfAvailable()).thenReturn(null);
        ChatRedisCache redisCache = mock(ChatRedisCache.class);
        when(redisCache.lockKey("session-a")).thenReturn("chat:lock:session-a");
        return new ChatSessionLock(redissonProvider, redisProvider, new AgentRedisProperties(), redisCache);
    }
}
