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

public record LongTermMemoryView(
        long memoryId,
        String memoryType,
        String content,
        String summary,
        double importanceScore,
        double confidenceScore,
        String status,
        String scopeType,
        String scopeId,
        String sourceSessionId,
        int accessCount,
        Instant lastAccessTime,
        Instant expireTime,
        Long replacedBy,
        int version,
        String metadata,
        Instant createTime,
        Instant updateTime
) {
}
