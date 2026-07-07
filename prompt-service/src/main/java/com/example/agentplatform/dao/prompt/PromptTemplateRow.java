package com.example.agentplatform.dao.prompt;

import java.sql.Timestamp;

public record PromptTemplateRow(String id, String scene, String name, String description, String status,
                                String activeVersionId, String ownerUserId, String visibility,
                                Timestamp createTime, Timestamp updateTime) {
    public PromptTemplateRow(String id, String scene, String name, String description, String status,
                             String activeVersionId, Timestamp createTime, Timestamp updateTime) {
        this(id, scene, name, description, status, activeVersionId, "legacy-user", "PRIVATE", createTime, updateTime);
    }
}
