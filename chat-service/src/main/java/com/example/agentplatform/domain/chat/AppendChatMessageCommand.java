package com.example.agentplatform.domain.chat;

import java.time.Instant;
import java.util.Map;

public record AppendChatMessageCommand(
        String sessionId,
        String userId,
        String role,
        String content,
        int tokenCount,
        String clientMessageId,
        String replyToMessageId,
        Map<String, Object> metadata,
        Instant createTime
) {
    public AppendChatMessageCommand {
        metadata = metadata == null ? Map.of() : metadata;
    }
}
