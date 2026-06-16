package com.example.agentplatform.service.chat;

import com.example.agentplatform.common.redis.AgentRedisKeys;
import com.example.agentplatform.common.redis.AgentRedisProperties;
import com.example.agentplatform.common.redis.AgentRedisTtl;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class ChatStreamReplayBuffer {
    private final ObjectMapper objectMapper;
    private final StringRedisTemplate redisTemplate;
    private final AgentRedisProperties properties;
    private final AgentRedisKeys keys;
    private final Duration fallbackTtl;
    private final int maxEvents;
    private final Map<String, ReplayState> fallbackStreams = new ConcurrentHashMap<>();

    public ChatStreamReplayBuffer(ObjectProvider<StringRedisTemplate> redisTemplate, ObjectMapper objectMapper, AgentRedisProperties properties) {
        this.redisTemplate = redisTemplate.getIfAvailable();
        this.objectMapper = objectMapper == null ? new ObjectMapper() : objectMapper;
        this.properties = properties;
        this.keys = new AgentRedisKeys(properties == null ? "dev" : properties.getEnv());
        this.fallbackTtl = Duration.ofSeconds(streamProperties().getReplayTtlSeconds());
        this.maxEvents = Math.max(1, streamProperties().getMaxEvents());
    }

    ChatStreamReplayBuffer(Duration ttl, int maxEvents) {
        this.redisTemplate = null;
        this.objectMapper = new ObjectMapper();
        this.properties = new AgentRedisProperties();
        this.keys = new AgentRedisKeys("test");
        this.fallbackTtl = ttl;
        this.maxEvents = Math.max(1, maxEvents);
    }

    public void append(String streamId, ChatStreamEvent event) {
        if (streamId == null || streamId.isBlank() || event == null) {
            return;
        }
        if (!appendToRedis(streamId, event)) {
            appendToFallback(streamId, event);
        }
    }

    public List<ChatStreamEvent> replay(String streamId, long lastEventId) {
        List<ChatStreamEvent> redisEvents = replayFromRedis(streamId, lastEventId);
        if (redisEvents != null) {
            if (!redisEvents.isEmpty() || redisStreamExists(streamId)) {
                return redisEvents;
            }
        }
        return replayFromFallback(streamId, lastEventId);
    }

    public List<ChatStreamEvent> replayOrError(String streamId, long lastEventId) {
        List<ChatStreamEvent> events = replay(streamId, lastEventId);
        if (!events.isEmpty() || streamExists(streamId)) {
            return events;
        }
        return List.of(new ChatStreamEvent(lastEventId + 1, ChatStreamEventType.ERROR, Map.of("message", "stream replay buffer missing or expired")));
    }

    public void cancel(String streamId) {
        if (streamId == null || streamId.isBlank()) {
            return;
        }
        if (redisTemplate != null && properties != null && properties.isEnabled()) {
            try {
                String key = keys.chatStreamCancel(streamId);
                redisTemplate.opsForValue().set(key, "true", cancelTtl());
            } catch (Exception ignored) {
            }
        }
    }

    public boolean isCancelled(String streamId) {
        if (streamId == null || streamId.isBlank()) {
            return false;
        }
        if (redisTemplate != null && properties != null && properties.isEnabled()) {
            try {
                return Boolean.parseBoolean(redisTemplate.opsForValue().get(keys.chatStreamCancel(streamId)));
            } catch (Exception ignored) {
            }
        }
        return false;
    }

    private boolean appendToRedis(String streamId, ChatStreamEvent event) {
        if (redisTemplate == null || properties == null || !properties.isEnabled()) {
            return false;
        }
        try {
            String key = keys.chatStreamEvents(streamId);
            Map<String, String> fields = new HashMap<>();
            fields.put("eventId", Long.toString(event.id()));
            fields.put("eventType", event.type().name());
            fields.put("dataJson", objectMapper.writeValueAsString(event.data()));
            fields.put("createTime", Instant.now().toString());
            redisTemplate.opsForStream().add(MapRecord.create(key, fields));
            redisTemplate.opsForStream().trim(key, maxEvents);
            redisTemplate.expire(key, replayTtl());
            redisTemplate.opsForValue().set(keys.chatStreamState(streamId), "active", replayTtl());
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private List<ChatStreamEvent> replayFromRedis(String streamId, long lastEventId) {
        if (redisTemplate == null || properties == null || !properties.isEnabled()) {
            return null;
        }
        try {
            String key = keys.chatStreamEvents(streamId);
            List<MapRecord<String, Object, Object>> records = redisTemplate.opsForStream().range(key, Range.unbounded());
            if (records == null || records.isEmpty()) {
                return List.of();
            }
            return records.stream()
                    .map(this::event)
                    .filter(event -> event != null && event.id() > lastEventId)
                    .sorted(Comparator.comparingLong(ChatStreamEvent::id))
                    .toList();
        } catch (Exception ignored) {
            return null;
        }
    }

    private ChatStreamEvent event(MapRecord<String, Object, Object> record) {
        Map<Object, Object> value = record.getValue();
        try {
            long id = Long.parseLong(String.valueOf(value.get("eventId")));
            ChatStreamEventType type = ChatStreamEventType.valueOf(String.valueOf(value.get("eventType")));
            Map<String, Object> data = objectMapper.readValue(String.valueOf(value.get("dataJson")), new TypeReference<>() {});
            return new ChatStreamEvent(id, type, data);
        } catch (Exception ignored) {
            return null;
        }
    }

    private boolean streamExists(String streamId) {
        return redisStreamExists(streamId) || fallbackStreams.containsKey(streamId);
    }

    private boolean redisStreamExists(String streamId) {
        if (redisTemplate == null || properties == null || !properties.isEnabled()) {
            return false;
        }
        try {
            Boolean exists = redisTemplate.hasKey(keys.chatStreamEvents(streamId));
            if (Boolean.TRUE.equals(exists)) {
                return true;
            }
            return Boolean.TRUE.equals(redisTemplate.hasKey(keys.chatStreamState(streamId)));
        } catch (Exception ignored) {
            return false;
        }
    }

    private void appendToFallback(String streamId, ChatStreamEvent event) {
        cleanupFallback();
        ReplayState state = fallbackStreams.computeIfAbsent(streamId, ignored -> new ReplayState(new ArrayDeque<>(), expiresAt()));
        synchronized (state) {
            state.expiresAt = expiresAt();
            state.events.addLast(event);
            while (state.events.size() > maxEvents) {
                state.events.removeFirst();
            }
        }
    }

    private List<ChatStreamEvent> replayFromFallback(String streamId, long lastEventId) {
        cleanupFallback();
        ReplayState state = fallbackStreams.get(streamId);
        if (state == null) {
            return List.of();
        }
        synchronized (state) {
            return state.events.stream()
                    .filter(event -> event.id() > lastEventId)
                    .sorted(Comparator.comparingLong(ChatStreamEvent::id))
                    .toList();
        }
    }

    private Instant expiresAt() {
        return Instant.now().plus(fallbackTtl);
    }

    private void cleanupFallback() {
        Instant now = Instant.now();
        List<String> expired = new ArrayList<>();
        fallbackStreams.forEach((streamId, state) -> {
            if (state.expiresAt.isBefore(now)) {
                expired.add(streamId);
            }
        });
        expired.forEach(fallbackStreams::remove);
    }

    private Duration replayTtl() {
        return AgentRedisTtl.ttl(streamProperties().getReplayTtlSeconds(), properties == null ? 0 : properties.getTtlJitterRatio());
    }

    private Duration cancelTtl() {
        return AgentRedisTtl.ttl(streamProperties().getCancelTtlSeconds(), properties == null ? 0 : properties.getTtlJitterRatio());
    }

    private AgentRedisProperties.Stream streamProperties() {
        return properties == null ? new AgentRedisProperties.Stream() : properties.getStream();
    }

    private static final class ReplayState {
        private final Deque<ChatStreamEvent> events;
        private Instant expiresAt;

        private ReplayState(Deque<ChatStreamEvent> events, Instant expiresAt) {
            this.events = events;
            this.expiresAt = expiresAt;
        }
    }
}
