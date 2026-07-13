package com.example.agentplatform.dao.chat;

import java.sql.Timestamp;

public record ChatMessageInsert(
        String id,
        String sessionId,
        long sequenceNo,
        String clientMessageId,
        String replyToMessageId,
        String role,
        String content,
        int tokenCount,
        String status,
        long contentRevision,
        String metadataJson,
        Timestamp createTime,
        Timestamp updateTime
) {
}
