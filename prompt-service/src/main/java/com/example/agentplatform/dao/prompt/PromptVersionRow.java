package com.example.agentplatform.dao.prompt;

import java.sql.Timestamp;

public record PromptVersionRow(String id, String templateId, int versionNo, String content, String variablesJson, String status, Timestamp createTime) {
}
