package com.example.agentplatform.domain.chat;

import java.time.Instant;

public record ChatSessionState(
        String id,
        String userId,
        String title,
        String summary,
        long version,
        long nextMessageSequence,
        long lastMessageSequence,
        long summaryVersion,
        long summaryUpToSequence,
        long summaryRequestedUpToSequence,
        long messageCount,
        long hotMessageCount,
        long archivedUpToSequence,
        Instant lastActivityTime,
        Instant createTime,
        Instant updateTime
) {
}
