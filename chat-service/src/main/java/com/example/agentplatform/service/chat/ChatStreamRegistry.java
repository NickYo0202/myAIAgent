package com.example.agentplatform.service.chat;

import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

@Component
public class ChatStreamRegistry {
    private final ConcurrentMap<String, ActiveChatStream> activeStreams = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, String> streamOwners = new ConcurrentHashMap<>();

    public void register(String streamId, ActiveChatStream activeStream) {
        if (streamId == null || streamId.isBlank() || activeStream == null) {
            return;
        }
        activeStreams.put(streamId, activeStream);
        if (activeStream.userId() != null && !activeStream.userId().isBlank()) {
            streamOwners.put(streamId, activeStream.userId());
        }
    }

    public Optional<ActiveChatStream> active(String streamId) {
        if (streamId == null || streamId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(activeStreams.get(streamId));
    }

    public Optional<String> owner(String streamId) {
        if (streamId == null || streamId.isBlank()) {
            return Optional.empty();
        }
        ActiveChatStream active = activeStreams.get(streamId);
        if (active != null && active.userId() != null && !active.userId().isBlank()) {
            return Optional.of(active.userId());
        }
        return Optional.ofNullable(streamOwners.get(streamId));
    }

    public void removeActive(String streamId) {
        if (streamId != null && !streamId.isBlank()) {
            activeStreams.remove(streamId);
        }
    }
}
