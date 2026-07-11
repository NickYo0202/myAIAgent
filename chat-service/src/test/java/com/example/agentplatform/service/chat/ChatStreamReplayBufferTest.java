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
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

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

    @Test
    void ownerIsWrittenAndReadFromRedis() {
        RedisMocks mocks = redisMocks();
        ChatStreamReplayBuffer buffer = redisBuffer(mocks.redis());
        when(mocks.values().get("agent:dev:chat:stream:s-owner:owner")).thenReturn("user-a");

        buffer.registerOwner("s-owner", "user-a");

        verify(mocks.values()).set(eq("agent:dev:chat:stream:s-owner:owner"), eq("user-a"), any(Duration.class));
        assertEquals("user-a", buffer.owner("s-owner").orElseThrow());
    }

    @Test
    void ownerFallsBackToMemoryWhenRedisUnavailable() {
        RedisMocks mocks = redisMocks();
        doThrow(new IllegalStateException("redis down")).when(mocks.values()).set(eq("agent:dev:chat:stream:s-fallback:owner"), anyString(), any(Duration.class));
        when(mocks.values().get("agent:dev:chat:stream:s-fallback:owner")).thenThrow(new IllegalStateException("redis down"));
        ChatStreamReplayBuffer buffer = redisBuffer(mocks.redis());

        buffer.registerOwner("s-fallback", "user-a");

        assertEquals("user-a", buffer.owner("s-fallback").orElseThrow());
    }

    @Test
    void reserveOwnerDoesNotOverwriteExistingRedisOwner() {
        RedisMocks mocks = redisMocks();
        ChatStreamReplayBuffer buffer = redisBuffer(mocks.redis());
        when(mocks.values().get("agent:dev:chat:stream:s-reserve:owner")).thenReturn("user-a");
        when(mocks.redis().execute(any(DefaultRedisScript.class), eq(List.of(
                "agent:dev:chat:stream:s-reserve:events",
                "agent:dev:chat:stream:s-reserve:state",
                "agent:dev:chat:stream:s-reserve:owner"
        )), eq("user-b"), anyString())).thenReturn(0L);

        assertFalse(buffer.reserveOwner("s-reserve", "user-b"));
        assertEquals("user-a", buffer.owner("s-reserve").orElseThrow());
    }

    @Test
    void reserveOwnerRejectsExistingStreamWithoutOwner() {
        RedisMocks mocks = redisMocks();
        ChatStreamReplayBuffer buffer = redisBuffer(mocks.redis());
        when(mocks.values().get("agent:dev:chat:stream:s-missing-owner:owner")).thenReturn(null);
        when(mocks.redis().hasKey("agent:dev:chat:stream:s-missing-owner:events")).thenReturn(false);
        when(mocks.redis().hasKey("agent:dev:chat:stream:s-missing-owner:state")).thenReturn(true);
        when(mocks.redis().hasKey("agent:dev:chat:stream:s-missing-owner:owner")).thenReturn(false);
        when(mocks.redis().execute(any(DefaultRedisScript.class), eq(List.of(
                "agent:dev:chat:stream:s-missing-owner:events",
                "agent:dev:chat:stream:s-missing-owner:state",
                "agent:dev:chat:stream:s-missing-owner:owner"
        )), eq("user-b"), anyString())).thenReturn(-1L);

        assertFalse(buffer.reserveOwner("s-missing-owner", "user-b"));

        verify(mocks.values(), never()).setIfAbsent(eq("agent:dev:chat:stream:s-missing-owner:owner"), anyString(), any(Duration.class));
    }

    @Test
    void reserveOwnerFallsBackAtomicallyWhenRedisUnavailable() {
        RedisMocks mocks = redisMocks();
        when(mocks.redis().execute(any(DefaultRedisScript.class), anyList(), anyString(), anyString()))
                .thenThrow(new IllegalStateException("redis down"));
        when(mocks.values().get("agent:dev:chat:stream:s-local:owner")).thenThrow(new IllegalStateException("redis down"));
        when(mocks.redis().hasKey(anyString())).thenThrow(new IllegalStateException("redis down"));
        ChatStreamReplayBuffer buffer = redisBuffer(mocks.redis());

        assertTrue(buffer.reserveOwner("s-local", "user-a"));
        assertFalse(buffer.reserveOwner("s-local", "user-b"));
        assertEquals("user-a", buffer.owner("s-local").orElseThrow());
    }

    @Test
    void redisOwnerReservationStillAllowsFallbackReplayWhenAppendFallsBack() {
        RedisMocks mocks = redisMocks();
        AtomicBoolean ownerExists = new AtomicBoolean(false);
        when(mocks.redis().hasKey("agent:dev:chat:stream:s-mixed:events")).thenReturn(false);
        when(mocks.redis().hasKey("agent:dev:chat:stream:s-mixed:state")).thenReturn(false);
        when(mocks.redis().hasKey("agent:dev:chat:stream:s-mixed:owner")).thenAnswer(ignored -> ownerExists.get());
        when(mocks.redis().execute(any(DefaultRedisScript.class), eq(List.of(
                "agent:dev:chat:stream:s-mixed:events",
                "agent:dev:chat:stream:s-mixed:state",
                "agent:dev:chat:stream:s-mixed:owner"
        )), eq("user-a"), anyString())).thenAnswer(ignored -> {
            ownerExists.set(true);
            return 1L;
        });
        when(mocks.values().get("agent:dev:chat:stream:s-mixed:owner")).thenAnswer(ignored -> ownerExists.get() ? "user-a" : null);
        doThrow(new IllegalStateException("redis stream down")).when(mocks.stream()).add(any(MapRecord.class));
        when(mocks.stream().range(eq("agent:dev:chat:stream:s-mixed:events"), any(Range.class))).thenReturn(List.of());
        ChatStreamReplayBuffer buffer = redisBuffer(mocks.redis());

        assertTrue(buffer.reserveOwner("s-mixed", "user-a"));
        buffer.append("s-mixed", new ChatStreamEvent(1, ChatStreamEventType.TOKEN, Map.of("content", "fallback")));

        List<ChatStreamEvent> events = buffer.replay("s-mixed", 0);
        assertEquals(1, events.size());
        assertEquals("fallback", events.get(0).data().get("content"));
        assertEquals("user-a", buffer.owner("s-mixed").orElseThrow());
    }

    @Test
    void redisAppendRefreshesFallbackOwnerMirrorBeforeLaterFallbackAppend() {
        RedisMocks mocks = redisMocks();
        AtomicBoolean ownerExists = new AtomicBoolean(false);
        when(mocks.redis().hasKey("agent:dev:chat:stream:s-owner-mirror:events")).thenReturn(false);
        when(mocks.redis().hasKey("agent:dev:chat:stream:s-owner-mirror:state")).thenReturn(false);
        when(mocks.redis().hasKey("agent:dev:chat:stream:s-owner-mirror:owner")).thenAnswer(ignored -> ownerExists.get());
        when(mocks.redis().execute(any(DefaultRedisScript.class), eq(List.of(
                "agent:dev:chat:stream:s-owner-mirror:events",
                "agent:dev:chat:stream:s-owner-mirror:state",
                "agent:dev:chat:stream:s-owner-mirror:owner"
        )), eq("user-a"), anyString())).thenAnswer(ignored -> {
            ownerExists.set(true);
            return 1L;
        });
        when(mocks.values().get("agent:dev:chat:stream:s-owner-mirror:owner")).thenAnswer(ignored -> ownerExists.get() ? "user-a" : null);
        when(mocks.stream().add(any(MapRecord.class)))
                .thenReturn(null)
                .thenThrow(new IllegalStateException("redis stream down"));
        ChatStreamReplayBuffer buffer = redisBuffer(mocks.redis());

        assertTrue(buffer.reserveOwner("s-owner-mirror", "user-a"));
        buffer.append("s-owner-mirror", new ChatStreamEvent(1, ChatStreamEventType.TOKEN, Map.of("content", "redis")));
        buffer.append("s-owner-mirror", new ChatStreamEvent(2, ChatStreamEventType.TOKEN, Map.of("content", "fallback")));

        assertEquals("user-a", buffer.owner("s-owner-mirror").orElseThrow());
        assertEquals(1, buffer.replay("s-owner-mirror", 1).size());
    }

    @Test
    void fallbackReservationKeepsLaterAppendsOutOfRedis() {
        RedisMocks mocks = redisMocks();
        when(mocks.redis().execute(any(DefaultRedisScript.class), anyList(), anyString(), anyString()))
                .thenThrow(new IllegalStateException("redis down"));
        when(mocks.values().get("agent:dev:chat:stream:s-fallback-only:owner")).thenThrow(new IllegalStateException("redis down"));
        when(mocks.redis().hasKey(anyString())).thenThrow(new IllegalStateException("redis down"));
        ChatStreamReplayBuffer buffer = redisBuffer(mocks.redis());

        assertTrue(buffer.reserveOwner("s-fallback-only", "user-a"));
        buffer.append("s-fallback-only", new ChatStreamEvent(1, ChatStreamEventType.TOKEN, Map.of("content", "local")));

        verify(mocks.stream(), never()).add(any(MapRecord.class));
        assertEquals(1, buffer.replay("s-fallback-only", 0).size());
    }

    @Test
    void ownerOnlyFallbackStateDoesNotCountAsReplayBuffer() {
        RedisMocks mocks = redisMocks();
        when(mocks.redis().execute(any(DefaultRedisScript.class), anyList(), eq("user-a"), anyString())).thenReturn(1L);
        when(mocks.values().get("agent:dev:chat:stream:s-owner-only:owner")).thenThrow(new IllegalStateException("redis down"));
        when(mocks.stream().range(eq("agent:dev:chat:stream:s-owner-only:events"), any(Range.class))).thenThrow(new IllegalStateException("redis down"));
        when(mocks.redis().hasKey(anyString())).thenThrow(new IllegalStateException("redis down"));
        ChatStreamReplayBuffer buffer = redisBuffer(mocks.redis());

        assertTrue(buffer.reserveOwner("s-owner-only", "user-a"));

        ChatStreamEvent event = buffer.replayOrError("s-owner-only", 7).get(0);
        assertEquals(8L, event.id());
        assertEquals(ChatStreamEventType.ERROR, event.type());
    }

    @Test
    void replayMergesRedisAndFallbackEvents() {
        RedisMocks mocks = redisMocks();
        ChatStreamReplayBuffer buffer = redisBuffer(mocks.redis());
        String key = "agent:dev:chat:stream:s-merge:events";
        MapRecord<String, Object, Object> redis = MapRecord.create(key, Map.of(
                "eventId", "1",
                "eventType", "TOKEN",
                "dataJson", "{\"content\":\"redis\"}",
                "createTime", "2026-06-16T00:00:00Z"
        ));
        AtomicBoolean failNextAppend = new AtomicBoolean(true);
        when(mocks.stream().range(eq(key), any(Range.class))).thenReturn(List.of(redis));
        doAnswer(invocation -> {
            if (failNextAppend.get()) {
                failNextAppend.set(false);
                throw new IllegalStateException("redis down");
            }
            return null;
        }).when(mocks.stream()).add(any(MapRecord.class));

        buffer.append("s-merge", new ChatStreamEvent(2, ChatStreamEventType.TOKEN, Map.of("content", "fallback")));

        List<ChatStreamEvent> events = buffer.replay("s-merge", 0);
        assertEquals(List.of(1L, 2L), events.stream().map(ChatStreamEvent::id).toList());
    }

    @Test
    void releaseOwnerUsesRedisCompareAndDeleteScript() {
        RedisMocks mocks = redisMocks();
        ChatStreamReplayBuffer buffer = redisBuffer(mocks.redis());

        buffer.releaseOwner("s-release", "user-a");

        verify(mocks.redis()).execute(any(DefaultRedisScript.class), eq(List.of("agent:dev:chat:stream:s-release:owner")), eq("user-a"));
    }

    @Test
    void appendRefreshesRedisOwnerTtlWhenOwnerExists() {
        RedisMocks mocks = redisMocks();
        ChatStreamReplayBuffer buffer = redisBuffer(mocks.redis());

        buffer.append("s-refresh", new ChatStreamEvent(1, ChatStreamEventType.TOKEN, Map.of("content", "A")));

        verify(mocks.redis()).hasKey("agent:dev:chat:stream:s-refresh:owner");
        verify(mocks.redis()).expire(eq("agent:dev:chat:stream:s-refresh:owner"), any(Duration.class));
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
