package com.example.agentplatform.domain.prompt;

import java.time.Instant;

public record PromptTemplate(String templateId, String scene, String name, String description, String status,
                             String activeVersionId, Instant createTime, Instant updateTime,
                             String ownerUserId, String visibility) {
    public PromptTemplate(String templateId, String scene, String name, String description, String status,
                          String activeVersionId, Instant createTime, Instant updateTime) {
        this(templateId, scene, name, description, status, activeVersionId, createTime, updateTime, "legacy-user", "PRIVATE");
    }
}
