package com.example.agentplatform.dao.prompt;

import java.sql.Timestamp;

public record PromptTemplateRow(String id, String scene, String name, String description, String status, String activeVersionId, Timestamp createTime, Timestamp updateTime) {
}
