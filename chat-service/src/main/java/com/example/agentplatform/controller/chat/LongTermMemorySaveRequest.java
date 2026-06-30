package com.example.agentplatform.controller.chat;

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

import java.util.*;

public record LongTermMemorySaveRequest(String sessionId, String content, String memoryType, double importanceScore, String userId) {
    public LongTermMemorySaveRequest(String sessionId, String content, String memoryType, double importanceScore) {
        this(sessionId, content, memoryType, importanceScore, null);
    }
}
