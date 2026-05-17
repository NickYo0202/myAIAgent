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

public record LongTermMemoryHit(
        long memoryId,
        String memoryType,
        String content,
        String summary,
        double vectorScore,
        double importanceScore,
        double finalScore,
        Instant createTime
) {
}
