package com.example.agentplatform.service.chat;

import org.junit.jupiter.api.Test;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatStreamRegistryTest {
    @Test
    void ownerIsOnlyAvailableWhileStreamIsActive() {
        ChatStreamRegistry registry = new ChatStreamRegistry();
        registry.register("stream-a", new ActiveChatStream(
                "session-a",
                "user-a",
                "message-a",
                new StringBuilder(),
                new AtomicBoolean(false),
                new AtomicBoolean(false),
                new ConcurrentHashMap<>()
        ));

        assertEquals("user-a", registry.owner("stream-a").orElseThrow());

        registry.removeActive("stream-a");

        assertTrue(registry.owner("stream-a").isEmpty());
    }

    @Test
    void registerDoesNotOverwriteExistingActiveStream() {
        ChatStreamRegistry registry = new ChatStreamRegistry();
        assertTrue(registry.register("stream-a", active("user-a")));

        assertFalse(registry.register("stream-a", active("user-b")));

        assertEquals("user-a", registry.owner("stream-a").orElseThrow());
    }

    private ActiveChatStream active(String userId) {
        return new ActiveChatStream(
                "session-a",
                userId,
                "message-a",
                new StringBuilder(),
                new AtomicBoolean(false),
                new AtomicBoolean(false),
                new ConcurrentHashMap<>()
        );
    }
}
