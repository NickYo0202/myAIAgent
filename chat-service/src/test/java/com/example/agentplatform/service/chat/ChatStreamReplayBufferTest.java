package com.example.agentplatform.service.chat;

import com.example.agentplatform.common.redis.AgentRedisProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChatStreamReplayBufferTest {
    @Test
    void appendsAndReplaysEventsFromRedisStream() {
        RedisMocks mocks = redisMocks();
        ChatStreamReplayBuffer buffer = redisBuffer(mocks.redis());
        String key = "agent:dev:chat:stream:s-redis:events";
        MapRecord<String, Object, Object> meta = MapRecord.create(key, Map.of(
                "eventId", "1",
                "eventType", "META",
                "dataJson", "{\"provider\":\"deepseek\"}",
                "createTime", "2026-06-16T00:00:00Z"
        ));
        MapRecord<String, Object, Object> token = MapRecord.create(key, Map.of(
                "eventId", "2",
                "eventType", "TOKEN",
                "dataJson", "{\"content\":\"A\"}",
                "createTime", "2026-06-16T00:00:01Z"
        ));
        when(mocks.stream().range(eq(key), any(Range.class))).thenReturn(List.of(meta, token));

        buffer.append("s-redis", new ChatStreamEvent(1, ChatStreamEventType.META, Map.of("provider", "deepseek")));
        List<ChatStreamEvent> events = buffer.replay("s-redis", 1);

        verify(mocks.stream()).add(any(MapRecord.class));
        verify(mocks.stream()).trim(key, 1024);
        verify(mocks.redis(), atLeastOnce()).expire(eq(key), any(Duration.class));
        assertEquals(1, events.size());
        assertEquals(2L, events.get(0).id());
        assertEquals(ChatStreamEventType.TOKEN, events.get(0).type());
        assertEquals("A", events.get(0).data().get("content"));
    }

    @Test
    void missingRedisStreamReturnsErrorEvent() {
        RedisMocks mocks = redisMocks();
        ChatStreamReplayBuffer buffer = redisBuffer(mocks.redis());
        when(mocks.stream().range(anyString(), any(Range.class))).thenReturn(List.of());
        when(mocks.redis().hasKey(anyString())).thenReturn(false);

        ChatStreamEvent event = buffer.replayOrError("missing", 7).get(0);

        assertEquals(8L, event.id());
        assertEquals(ChatStreamEventType.ERROR, event.type());
    }

    @Test
    void redisWriteFailureFallsBackToInMemoryReplay() {
        RedisMocks mocks = redisMocks();
        doThrow(new IllegalStateException("redis down")).when(mocks.stream()).add(any(MapRecord.class));
        when(mocks.stream().range(anyString(), any(Range.class))).thenThrow(new IllegalStateException("redis down"));
        ChatStreamReplayBuffer buffer = redisBuffer(mocks.redis());

        buffer.append("fallback", new ChatStreamEvent(1, ChatStreamEventType.TOKEN, Map.of("content", "local")));

        List<ChatStreamEvent> events = buffer.replay("fallback", 0);
        assertEquals(1, events.size());
        assertEquals("local", events.get(0).data().get("content"));
    }

    @Test
    void cancelWritesRedisCancelKeyAndCanBeReadBack() {
        RedisMocks mocks = redisMocks();
        ChatStreamReplayBuffer buffer = redisBuffer(mocks.redis());
        when(mocks.values().get("agent:dev:chat:stream:s-cancel:cancel")).thenReturn("true");

        buffer.cancel("s-cancel");

        verify(mocks.values()).set(eq("agent:dev:chat:stream:s-cancel:cancel"), eq("true"), any(Duration.class));
        assertTrue(buffer.isCancelled("s-cancel"));
    }

    private ChatStreamReplayBuffer redisBuffer(StringRedisTemplate redis) {
        ObjectProvider<StringRedisTemplate> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(redis);
        return new ChatStreamReplayBuffer(provider, new ObjectMapper(), new AgentRedisProperties());
    }

    private RedisMocks redisMocks() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        StreamOperations<String, Object, Object> stream = mock(StreamOperations.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForStream()).thenReturn(stream);
        when(redis.opsForValue()).thenReturn(values);
        when(redis.expire(anyString(), any(Duration.class))).thenReturn(true);
        when(redis.hasKey(anyString())).thenReturn(true);
        return new RedisMocks(redis, stream, values);
    }

    private record RedisMocks(StringRedisTemplate redis, StreamOperations<String, Object, Object> stream, ValueOperations<String, String> values) {
    }
}
