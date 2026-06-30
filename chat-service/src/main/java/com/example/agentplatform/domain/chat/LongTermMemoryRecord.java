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

public record LongTermMemoryRecord(
        long id,
        String userId,
        String memoryType,
        String content,
        String summary,
        String vectorId,
        String collectionName,
        double importanceScore,
        double confidenceScore,
        String status,
        String scopeType,
        String scopeId,
        String sourceSessionId,
        String sourceMessageId,
        String sourceType,
        int accessCount,
        Instant lastAccessTime,
        Instant expireTime,
        Long replacedBy,
        int version,
        String metadata,
        Instant createTime,
        Instant updateTime
) {
    public LongTermMemoryView view() {
        return new LongTermMemoryView(id, memoryType, content, summary, importanceScore, confidenceScore, status, scopeType, scopeId, sourceSessionId, accessCount, lastAccessTime, expireTime, replacedBy, version, metadata, createTime, updateTime);
    }
}
