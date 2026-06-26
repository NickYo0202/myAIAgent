package com.example.agentplatform.domain.prompt;

import java.time.Instant;

public record PromptCallLog(String logId, String templateId, String versionId, String scene, String caller, boolean success, long latencyMs, Instant createTime) {
}
