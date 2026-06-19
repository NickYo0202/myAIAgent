package com.example.agentplatform.domain.prompt;

import java.time.Instant;
import java.util.List;

public record PromptTemplateVersion(String versionId, String templateId, int versionNo, String content, List<String> variables, String status, Instant createTime) {
}
