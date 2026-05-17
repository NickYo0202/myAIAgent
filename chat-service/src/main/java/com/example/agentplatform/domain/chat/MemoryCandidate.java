package com.example.agentplatform.domain.chat;

import com.example.agentplatform.controller.chat.*;
import com.example.agentplatform.service.chat.*;
import com.example.agentplatform.domain.chat.*;
import com.example.agentplatform.dao.chat.*;
import com.example.agentplatform.util.chat.*;
import com.example.agentplatform.util.chat.client.*;
import com.example.agentplatform.util.chat.embedding.*;
import com.example.agentplatform.util.chat.redis.*;
import com.example.agentplatform.util.chat.vector.*;

import java.time.Instant;
import java.util.*;

public record MemoryCandidate(
        boolean shouldSave,
        String memoryType,
        String content,
        String summary,
        double importanceScore,
        double confidenceScore,
        Instant expireTime,
        String sourceSessionId,
        String sourceMessageId,
        String sourceType,
        String metadata
) {
    public MemoryCandidate withSource(String sessionId, String messageId, String sourceType) {
        return new MemoryCandidate(shouldSave, memoryType, content, summary, importanceScore, confidenceScore, expireTime, sessionId, messageId, sourceType, metadata);
    }
}
