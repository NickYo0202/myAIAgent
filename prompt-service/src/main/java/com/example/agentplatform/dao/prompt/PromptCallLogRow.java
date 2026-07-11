package com.example.agentplatform.dao.prompt;

import java.sql.Timestamp;

public record PromptCallLogRow(String id, String templateId, String versionId, String scene, String ownerUserId, String variablesJson, String renderedPrompt, String caller, boolean success, long latencyMs, Timestamp createTime) {
    public PromptCallLogRow(String id, String templateId, String versionId, String scene, String variablesJson, String renderedPrompt, String caller, boolean success, long latencyMs, Timestamp createTime) {
        this(id, templateId, versionId, scene, "legacy-user", variablesJson, renderedPrompt, caller, success, latencyMs, createTime);
    }
}
