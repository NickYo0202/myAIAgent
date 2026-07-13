package com.example.agentplatform.common.redis;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;

public class AgentRedisKeys {
    private final String prefix;

    public AgentRedisKeys(String env) {
        String normalized = env == null || env.isBlank() ? "dev" : env.trim().toLowerCase(Locale.ROOT);
        this.prefix = "agent:" + normalized + ":";
    }

    public String chatRecent(String sessionId) {
        return prefix + "chat:session:" + clean(sessionId) + ":recent";
    }

    public String chatRecentTail(String sessionId) {
        return chatRecent(sessionId) + ":tail";
    }

    public String chatSummary(String sessionId) {
        return prefix + "chat:session:" + clean(sessionId) + ":summary";
    }

    public String chatState(String sessionId) {
        return prefix + "chat:session:" + clean(sessionId) + ":state";
    }

    public String chatLock(String sessionId) {
        return prefix + "lock:chat:session:" + clean(sessionId);
    }

    public String chatStreamEvents(String streamId) {
        return prefix + "chat:stream:" + clean(streamId) + ":events";
    }

    public String chatStreamState(String streamId) {
        return prefix + "chat:stream:" + clean(streamId) + ":state";
    }

    public String chatStreamOwner(String streamId) {
        return prefix + "chat:stream:" + clean(streamId) + ":owner";
    }

    public String chatStreamCancel(String streamId) {
        return prefix + "chat:stream:" + clean(streamId) + ":cancel";
    }

    public String chatSummaryTasks() {
        return prefix + "chat:summary:tasks";
    }

    public String embedding(String model, String text) {
        return prefix + "embedding:" + clean(model) + ":" + sha256(text);
    }

    public String ragResult(String kbId, long kbVersion, String queryHash) {
        return prefix + "rag:result:" + clean(kbId) + ":" + kbVersion + ":" + clean(queryHash);
    }

    public String kbVersion(String kbId) {
        return prefix + "kb:version:" + clean(kbId);
    }

    public String memorySearch(String userId, long memoryVersion, String queryHash) {
        return prefix + "memory:search:" + clean(userId) + ":" + memoryVersion + ":" + clean(queryHash);
    }

    public String memoryVersion(String userId) {
        return prefix + "memory:version:" + clean(userId);
    }

    public String hash(String value) {
        return sha256(value);
    }

    private String clean(String value) {
        if (value == null || value.isBlank()) {
            return "default";
        }
        return value.trim().replaceAll("[^A-Za-z0-9_.-]", "_");
    }

    private String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest((value == null ? "" : value).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception exception) {
            throw new IllegalStateException("SHA-256 不可用", exception);
        }
    }
}
