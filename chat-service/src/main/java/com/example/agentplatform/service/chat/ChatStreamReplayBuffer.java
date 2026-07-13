package com.example.agentplatform.service.chat;

import com.example.agentplatform.common.redis.AgentRedisKeys;
import com.example.agentplatform.common.redis.AgentRedisProperties;
import com.example.agentplatform.common.redis.AgentRedisTtl;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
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
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class ChatStreamReplayBuffer {
    private static final DefaultRedisScript<Long> RESERVE_OWNER_SCRIPT = new DefaultRedisScript<>(
            """
            if redis.call('get', KEYS[3]) then
                return 0
            end
            if redis.call('exists', KEYS[1]) == 1 or redis.call('exists', KEYS[2]) == 1 then
                return -1
            end
            local result = redis.call('set', KEYS[3], ARGV[1], 'EX', ARGV[2], 'NX')
            if result then
                return 1
            end
            return 0
            """,
            Long.class
    );
    private static final DefaultRedisScript<Long> RELEASE_OWNER_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class
    );

    private final ObjectMapper objectMapper;
    private final StringRedisTemplate redisTemplate;
    private final AgentRedisProperties properties;
    private final AgentRedisKeys keys;
    private final Duration fallbackTtl;
    private final int maxEvents;
    private final Map<String, ReplayState> fallbackStreams = new ConcurrentHashMap<>();

    @Autowired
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
        if (fallbackOnly(streamId) || !appendToRedis(streamId, event)) {
            appendToFallback(streamId, event);
        }
    }

    void registerOwner(String streamId, String userId) {
        if (streamId == null || streamId.isBlank() || userId == null || userId.isBlank()) {
            return;
        }
        if (!registerOwnerInRedis(streamId, userId)) {
            registerOwnerInFallback(streamId, userId);
        }
    }

    public boolean reserveOwner(String streamId, String userId) {
        if (streamId == null || streamId.isBlank() || userId == null || userId.isBlank()) {
            return false;
        }
        Boolean redisReserved = reserveOwnerInRedis(streamId, userId);
        if (redisReserved != null) {
            if (redisReserved) {
                registerOwnerInFallback(streamId, userId);
            }
            return redisReserved;
        }
        return reserveOwnerInFallback(streamId, userId);
    }

    public void releaseOwner(String streamId, String userId) {
        if (streamId == null || streamId.isBlank() || userId == null || userId.isBlank()) {
            return;
        }
        releaseOwnerInRedis(streamId, userId);
        releaseOwnerInFallback(streamId, userId);
    }

    public Optional<String> owner(String streamId) {
        if (streamId == null || streamId.isBlank()) {
            return Optional.empty();
        }
        Optional<String> redisOwner = ownerFromRedis(streamId);
        if (redisOwner.isPresent()) {
            return redisOwner;
        }
        return ownerFromFallback(streamId);
    }

    public List<ChatStreamEvent> replay(String streamId, long lastEventId) {
        List<ChatStreamEvent> redisEvents = replayFromRedis(streamId, lastEventId);
        List<ChatStreamEvent> fallbackEvents = replayFromFallback(streamId, lastEventId);
        if (redisEvents != null) {
            if (!redisEvents.isEmpty() || !fallbackEvents.isEmpty()) {
                return mergeEvents(redisEvents, fallbackEvents);
            }
            if (redisReplayExists(streamId)) {
                return List.of();
            }
        }
        return fallbackEvents;
    }

    public List<ChatStreamEvent> replayOrError(String streamId, long lastEventId) {
        List<ChatStreamEvent> events = replay(streamId, lastEventId);
        if (!events.isEmpty() || replayBufferExists(streamId)) {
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
            refreshOwnerTtlInRedis(streamId);
            refreshFallbackOwner(streamId);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean registerOwnerInRedis(String streamId, String userId) {
        if (redisTemplate == null || properties == null || !properties.isEnabled()) {
            return false;
        }
        try {
            redisTemplate.opsForValue().set(keys.chatStreamOwner(streamId), userId, replayTtl());
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private Boolean reserveOwnerInRedis(String streamId, String userId) {
        if (redisTemplate == null || properties == null || !properties.isEnabled()) {
            return null;
        }
        try {
            Long result = redisTemplate.execute(
                    RESERVE_OWNER_SCRIPT,
                    List.of(keys.chatStreamEvents(streamId), keys.chatStreamState(streamId), keys.chatStreamOwner(streamId)),
                    userId,
                    Long.toString(Math.max(1, replayTtl().toSeconds()))
            );
            return Long.valueOf(1L).equals(result);
        } catch (Exception ignored) {
            return null;
        }
    }

    private boolean releaseOwnerInRedis(String streamId, String userId) {
        if (redisTemplate == null || properties == null || !properties.isEnabled()) {
            return false;
        }
        try {
            redisTemplate.execute(RELEASE_OWNER_SCRIPT, List.of(keys.chatStreamOwner(streamId)), userId);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private Optional<String> ownerFromRedis(String streamId) {
        if (redisTemplate == null || properties == null || !properties.isEnabled()) {
            return Optional.empty();
        }
        try {
            String owner = redisTemplate.opsForValue().get(keys.chatStreamOwner(streamId));
            if (owner == null || owner.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(owner);
        } catch (Exception ignored) {
            return Optional.empty();
        }
    }

    private void refreshOwnerTtlInRedis(String streamId) {
        if (redisTemplate == null || properties == null || !properties.isEnabled()) {
            return;
        }
        try {
            if (Boolean.TRUE.equals(redisTemplate.hasKey(keys.chatStreamOwner(streamId)))) {
                redisTemplate.expire(keys.chatStreamOwner(streamId), replayTtl());
            }
        } catch (Exception ignored) {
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

    public boolean streamExists(String streamId) {
        return redisStreamExists(streamId) || fallbackStreams.containsKey(streamId);
    }

    private boolean replayBufferExists(String streamId) {
        if (redisReplayExists(streamId)) {
            return true;
        }
        ReplayState state = fallbackStreams.get(streamId);
        if (state == null) {
            return false;
        }
        synchronized (state) {
            return !state.events.isEmpty();
        }
    }

    private boolean redisStreamExists(String streamId) {
        return redisReplayExists(streamId) || redisOwnerExists(streamId);
    }

    private boolean redisReplayExists(String streamId) {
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

    private boolean redisOwnerExists(String streamId) {
        if (redisTemplate == null || properties == null || !properties.isEnabled()) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(redisTemplate.hasKey(keys.chatStreamOwner(streamId)));
        } catch (Exception ignored) {
            return false;
        }
    }

    private void appendToFallback(String streamId, ChatStreamEvent event) {
        cleanupFallback();
        ReplayState state = fallbackStreams.computeIfAbsent(streamId, ignored -> new ReplayState(new ArrayDeque<>(), expiresAt(), null));
        synchronized (state) {
            state.expiresAt = expiresAt();
            state.events.addLast(event);
            while (state.events.size() > maxEvents) {
                state.events.removeFirst();
            }
        }
    }

    private void refreshFallbackOwner(String streamId) {
        ReplayState state = fallbackStreams.get(streamId);
        if (state == null) {
            return;
        }
        synchronized (state) {
            if (state.owner != null && !state.owner.isBlank()) {
                state.expiresAt = expiresAt();
            }
        }
    }

    private void registerOwnerInFallback(String streamId, String userId) {
        cleanupFallback();
        ReplayState state = fallbackStreams.computeIfAbsent(streamId, ignored -> new ReplayState(new ArrayDeque<>(), expiresAt(), null));
        synchronized (state) {
            state.expiresAt = expiresAt();
            state.owner = userId;
        }
    }

    private boolean reserveOwnerInFallback(String streamId, String userId) {
        synchronized (fallbackStreams) {
            cleanupFallback();
            ReplayState existing = fallbackStreams.get(streamId);
            if (existing != null) {
                synchronized (existing) {
                    if (existing.owner != null && !existing.owner.isBlank()) {
                        return false;
                    }
                    if (!existing.events.isEmpty()) {
                        return false;
                    }
                    existing.expiresAt = expiresAt();
                    existing.owner = userId;
                    existing.fallbackOnly = true;
                    return true;
                }
            }
            fallbackStreams.put(streamId, new ReplayState(new ArrayDeque<>(), expiresAt(), userId, true));
            return true;
        }
    }

    private void releaseOwnerInFallback(String streamId, String userId) {
        synchronized (fallbackStreams) {
            ReplayState state = fallbackStreams.get(streamId);
            if (state == null) {
                return;
            }
            synchronized (state) {
                if (!userId.equals(state.owner)) {
                    return;
                }
                if (state.events.isEmpty()) {
                    fallbackStreams.remove(streamId);
                } else {
                    state.owner = null;
                }
            }
        }
    }

    private Optional<String> ownerFromFallback(String streamId) {
        cleanupFallback();
        ReplayState state = fallbackStreams.get(streamId);
        if (state == null) {
            return Optional.empty();
        }
        synchronized (state) {
            if (state.owner == null || state.owner.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(state.owner);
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

    private boolean fallbackOnly(String streamId) {
        ReplayState state = fallbackStreams.get(streamId);
        if (state == null) {
            return false;
        }
        synchronized (state) {
            return state.fallbackOnly;
        }
    }

    private List<ChatStreamEvent> mergeEvents(List<ChatStreamEvent> redisEvents, List<ChatStreamEvent> fallbackEvents) {
        Map<Long, ChatStreamEvent> byId = new HashMap<>();
        redisEvents.forEach(event -> byId.put(event.id(), event));
        fallbackEvents.forEach(event -> byId.putIfAbsent(event.id(), event));
        return byId.values().stream()
                .sorted(Comparator.comparingLong(ChatStreamEvent::id))
                .toList();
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
        private String owner;
        private boolean fallbackOnly;

        private ReplayState(Deque<ChatStreamEvent> events, Instant expiresAt, String owner) {
            this(events, expiresAt, owner, false);
        }

        private ReplayState(Deque<ChatStreamEvent> events, Instant expiresAt, String owner, boolean fallbackOnly) {
            this.events = events;
            this.expiresAt = expiresAt;
            this.owner = owner;
            this.fallbackOnly = fallbackOnly;
        }
    }
}
