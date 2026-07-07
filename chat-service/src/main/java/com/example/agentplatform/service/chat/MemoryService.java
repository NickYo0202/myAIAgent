package com.example.agentplatform.service.chat;

import com.example.agentplatform.controller.chat.*;
import com.example.agentplatform.service.chat.*;
import com.example.agentplatform.domain.chat.*;
import com.example.agentplatform.dao.chat.*;
import com.example.agentplatform.util.chat.*;
import com.example.agentplatform.util.chat.client.*;
import com.example.agentplatform.util.chat.embedding.*;
import com.example.agentplatform.util.chat.redis.*;
import com.example.agentplatform.util.chat.vector.*;

import org.springframework.web.bind.annotation.*;

import java.time.Instant;

import java.util.*;

public class MemoryService {
    private final ChatMemoryStore memoryStore;
    private final Map<String, ChatSession> sessions;
    private final int recentMessageLimit = Integer.parseInt(System.getenv().getOrDefault("MEMORY_RECENT_MESSAGE_LIMIT", "10"));
    private final int summaryTriggerTokens = Integer.parseInt(System.getenv().getOrDefault("MEMORY_SUMMARY_TRIGGER_TOKENS", "6000"));

    public MemoryService(ChatMemoryStore memoryStore, Map<String, ChatSession> sessions) {
        this.memoryStore = memoryStore;
        this.sessions = sessions;
    }

    public String updateSummaryIfNeeded(ChatSession session) {
        int totalTokens = session.messages().stream().filter(message -> !message.summarized()).mapToInt(ChatMessage::tokenCount).sum();
        long unsummarizedMessages = session.messages().stream().filter(message -> !message.summarized()).count();
        if (totalTokens < summaryTriggerTokens && unsummarizedMessages <= recentMessageLimit) {
            return session.summary();
        }
        return updateSummary(session);
    }

    public String updateSummary(ChatSession session) {
        List<ChatMessage> messages = session.messages();
        int keepFrom = Math.max(0, messages.size() - recentMessageLimit);
        List<ChatMessage> older = messages.subList(0, keepFrom);
        if (older.isEmpty()) {
            return session.summary();
        }
        StringBuilder summary = new StringBuilder();
        if (session.summary() != null && !session.summary().isBlank()) {
            summary.append(session.summary()).append("\n");
        }
        summary.append("已确认上下文：");
        older.stream().limit(30).forEach(message -> summary.append("\n- ").append(message.role()).append(": ").append(trim(message.content(), 120)));
        return trim(summary.toString(), 2000);
    }

    public void saveLongTermMemoryIfUseful(ChatSession session, String content) {
        if (content == null || content.length() < 12) {
            return;
        }
        List<String> signals = List.of("我希望", "我想", "优先", "不要", "使用", "项目", "长期", "以后");
        if (signals.stream().noneMatch(content::contains)) {
            return;
        }
        String owner = session == null || session.userId() == null || session.userId().isBlank() ? "legacy-unowned" : session.userId();
        UserMemory memory = new UserMemory(UUID.randomUUID().toString(), owner, "preference", content, 0.70, session == null ? "" : session.id(), Instant.now());
        memoryStore.saveMemory(memory);
    }

    public List<UserMemory> searchLongTermMemory(String query, int topK) {
        List<String> queryTokens = tokens(query);
        int limit = topK <= 0 ? 5 : Math.min(topK, 10);
        return memoryStore.loadMemories().stream()
                .sorted(Comparator.comparingDouble((UserMemory memory) -> score(queryTokens, memory.content())).reversed())
                .limit(limit)
                .toList();
    }

    private double score(List<String> queryTokens, String content) {
        Set<String> contentTokens = new HashSet<>(tokens(content));
        if (queryTokens.isEmpty()) {
            return 0;
        }
        return (double) queryTokens.stream().filter(contentTokens::contains).count() / queryTokens.size();
    }

    private List<String> tokens(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        return Arrays.stream(text.toLowerCase(Locale.ROOT).split("[^\\p{IsHan}A-Za-z0-9_]+"))
                .filter(token -> !token.isBlank())
                .toList();
    }

    private String trim(String value, int max) {
        return value == null ? "" : value.length() <= max ? value : value.substring(0, max) + "...";
    }
}
