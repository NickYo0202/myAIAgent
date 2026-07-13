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

import org.springframework.web.bind.annotation.*;

import java.time.Instant;

import java.util.*;

public record ChatMessage(String id, String role, String content, int tokenCount, boolean summarized,
                          Map<String, Object> metadata, Instant createTime, long sequenceNo, String status,
                          String clientMessageId, String replyToMessageId, long contentRevision, Instant updateTime) {
    public ChatMessage(String id, String role, String content, int tokenCount, boolean summarized,
                       Map<String, Object> metadata, Instant createTime) {
        this(id, role, content, tokenCount, summarized, metadata, createTime, 0L, "COMPLETED",
                null, null, 0L, createTime);
    }

    public ChatMessage {
        metadata = metadata == null ? Map.of() : metadata;
        status = status == null || status.isBlank() ? "COMPLETED" : status;
        updateTime = updateTime == null ? createTime : updateTime;
    }
}
