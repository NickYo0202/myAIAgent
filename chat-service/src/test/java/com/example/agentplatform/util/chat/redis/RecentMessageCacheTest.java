package com.example.agentplatform.util.chat.redis;

import com.example.agentplatform.common.redis.AgentRedisProperties;
import com.example.agentplatform.domain.chat.ChatMessage;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RecentMessageCacheTest {
    @Test
    void staleTailSequenceReloadsMysqlAndRebuildsRecentMessages() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        ListOperations<String, String> lists = mock(ListOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(redis.opsForList()).thenReturn(lists);
        when(values.get("agent:dev:chat:session:session-1:recent:tail")).thenReturn("4");
        ObjectProvider<StringRedisTemplate> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(redis);
        RecentMessageCache cache = new RecentMessageCache(provider, new ObjectMapper().findAndRegisterModules(), new AgentRedisProperties());
        List<ChatMessage> source = List.of(message("message-4", 4), message("message-5", 5));
        AtomicInteger loads = new AtomicInteger();

        List<ChatMessage> messages = cache.getOrLoad("session-1", 5, () -> {
            loads.incrementAndGet();
            return source;
        });

        assertEquals(source, messages);
        assertEquals(1, loads.get());
        verify(redis).delete(List.of(
                "agent:dev:chat:session:session-1:recent",
                "agent:dev:chat:session:session-1:recent:tail"
        ));
        verify(lists).rightPushAll(eq("agent:dev:chat:session:session-1:recent"), any(List.class));
        verify(values).set(eq("agent:dev:chat:session:session-1:recent:tail"), eq("5"), any(Duration.class));
    }

    @Test
    void appendTrimsRedisListToTwentyAndAdvancesTailSequence() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        ListOperations<String, String> lists = mock(ListOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(redis.opsForList()).thenReturn(lists);
        ObjectProvider<StringRedisTemplate> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(redis);
        RecentMessageCache cache = new RecentMessageCache(provider, new ObjectMapper().findAndRegisterModules(), new AgentRedisProperties());

        cache.append("session-1", message("message-21", 21));

        verify(lists).rightPush(eq("agent:dev:chat:session:session-1:recent"), any(String.class));
        verify(lists).trim("agent:dev:chat:session:session-1:recent", -20, -1);
        verify(values).set(eq("agent:dev:chat:session:session-1:recent:tail"), eq("21"), any(Duration.class));
    }

    @Test
    void matchingTailKeyWithMissingListReloadsMysql() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        ListOperations<String, String> lists = mock(ListOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(redis.opsForList()).thenReturn(lists);
        when(values.get("agent:dev:chat:session:session-1:recent:tail")).thenReturn("5");
        when(lists.range("agent:dev:chat:session:session-1:recent", 0, -1)).thenReturn(List.of());
        ObjectProvider<StringRedisTemplate> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(redis);
        RecentMessageCache cache = new RecentMessageCache(provider, new ObjectMapper().findAndRegisterModules(),
                new AgentRedisProperties());
        List<ChatMessage> source = List.of(message("message-5", 5));
        AtomicInteger loads = new AtomicInteger();

        List<ChatMessage> messages = cache.getOrLoad("session-1", 5, () -> {
            loads.incrementAndGet();
            return source;
        });

        assertEquals(source, messages);
        assertEquals(1, loads.get());
    }

    private ChatMessage message(String id, long sequence) {
        Instant now = Instant.parse("2026-07-13T00:00:00Z");
        return new ChatMessage(id, "user", "消息" + sequence, 2, false, Map.of(), now,
                sequence, "COMPLETED", null, null, 0, now);
    }
}
