package com.example.agentplatform.domain.prompt;

import java.time.Instant;

public record PromptCallLog(String logId, String templateId, String versionId, String scene, String caller, boolean success, long latencyMs, Instant createTime, String ownerUserId) {
    public PromptCallLog(String logId, String templateId, String versionId, String scene, String caller, boolean success, long latencyMs, Instant createTime) {
        this(logId, templateId, versionId, scene, caller, success, latencyMs, createTime, "legacy-user");
    }
}
