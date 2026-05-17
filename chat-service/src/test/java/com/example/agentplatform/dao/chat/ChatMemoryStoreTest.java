package com.example.agentplatform.dao.chat;

import com.example.agentplatform.controller.chat.*;
import com.example.agentplatform.service.chat.*;
import com.example.agentplatform.domain.chat.*;
import com.example.agentplatform.dao.chat.*;
import com.example.agentplatform.util.chat.*;
import com.example.agentplatform.util.chat.client.*;
import com.example.agentplatform.util.chat.embedding.*;
import com.example.agentplatform.util.chat.redis.*;
import com.example.agentplatform.util.chat.vector.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ChatMemoryStoreTest {
    @TempDir
    Path tempDir;

    @Test
    void jsonFallbackPersistsAndLoadsChatSessions() {
        ChatMemoryStore store = new ChatMemoryStore(null, tempDir);
        ChatMessage user = new ChatMessage("m-1", "user", "你好", 1, false, Map.of("source", "test"), Instant.parse("2026-05-17T00:00:00Z"));
        ChatMessage assistant = new ChatMessage("m-2", "assistant", "你好，有什么可以帮你？", 8, false, Map.of(), Instant.parse("2026-05-17T00:00:01Z"));
        ChatSession session = new ChatSession("s-1", "测试会话", "摘要", Instant.parse("2026-05-17T00:00:00Z"), Instant.parse("2026-05-17T00:00:02Z"), new ArrayList<>(List.of(user, assistant)));
        Map<String, ChatSession> sessions = new LinkedHashMap<>();
        sessions.put(session.id(), session);

        store.saveSessions(sessions);
        Map<String, ChatSession> loaded = store.loadSessions();

        assertTrue(loaded.containsKey("s-1"));
        assertEquals("测试会话", loaded.get("s-1").title());
        assertEquals(2, loaded.get("s-1").messages().size());
        assertEquals("assistant", loaded.get("s-1").messages().get(1).role());
    }
}
