package com.example.agentplatform.domain.prompt;

import java.time.Instant;

public record PromptTemplate(String templateId, String scene, String name, String description, String status, String activeVersionId, Instant createTime, Instant updateTime) {
}
