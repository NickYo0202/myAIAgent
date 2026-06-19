package com.example.agentplatform.dao.prompt;

import java.sql.Timestamp;

public record PromptCallLogRow(String id, String templateId, String versionId, String scene, String variablesJson, String renderedPrompt, String caller, boolean success, long latencyMs, Timestamp createTime) {
}
