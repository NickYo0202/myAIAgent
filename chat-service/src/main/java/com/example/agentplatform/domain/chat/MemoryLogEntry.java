package com.example.agentplatform.domain.chat;

import java.time.Instant;

public record MemoryLogEntry(
        long id,
        long memoryId,
        String action,
        String operator,
        String beforeContent,
        String afterContent,
        Instant createTime
) {
}
