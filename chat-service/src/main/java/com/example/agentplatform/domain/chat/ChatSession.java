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

public record ChatSession(String id, String title, String summary, Instant createTime, Instant updateTime,
                          List<ChatMessage> messages, String userId) {
    public ChatSession(String id, String title, String summary, Instant createTime, Instant updateTime, List<ChatMessage> messages) {
        this(id, title, summary, createTime, updateTime, messages, null);
    }

    public ChatSession {
        userId = userId == null ? "" : userId;
    }
}
