package com.example.agentplatform.service.chat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

@Component
public class ChatStreamReplayBuffer {
    private final Duration ttl;
    private final int maxEvents;
    private final Map<String, ReplayState> streams = new ConcurrentHashMap<>();

    public ChatStreamReplayBuffer() {
        this(Duration.ofMinutes(5), 512);
    }

    ChatStreamReplayBuffer(Duration ttl, int maxEvents) {
        this.ttl = ttl;
        this.maxEvents = maxEvents;
    }

    public void append(String streamId, ChatStreamEvent event) {
        if (streamId == null || streamId.isBlank() || event == null) {
            return;
        }
        cleanup();
        ReplayState state = streams.computeIfAbsent(streamId, ignored -> new ReplayState(new ArrayDeque<>(), expiresAt()));
        synchronized (state) {
            state.expiresAt = expiresAt();
            state.events.addLast(event);
            while (state.events.size() > maxEvents) {
                state.events.removeFirst();
            }
        }
    }

    public List<ChatStreamEvent> replay(String streamId, long lastEventId) {
        cleanup();
        ReplayState state = streams.get(streamId);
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

    public List<ChatStreamEvent> replayOrError(String streamId, long lastEventId) {
        List<ChatStreamEvent> events = replay(streamId, lastEventId);
        if (!events.isEmpty() || streams.containsKey(streamId)) {
            return events;
        }
        return List.of(new ChatStreamEvent(lastEventId + 1, ChatStreamEventType.ERROR, Map.of("message", "stream replay buffer missing or expired")));
    }

    private Instant expiresAt() {
        return Instant.now().plus(ttl);
    }

    private void cleanup() {
        Instant now = Instant.now();
        List<String> expired = new ArrayList<>();
        streams.forEach((streamId, state) -> {
            if (state.expiresAt.isBefore(now)) {
                expired.add(streamId);
            }
        });
        expired.forEach(streams::remove);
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
