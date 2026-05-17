package com.example.agentplatform.business.application.chat;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class QueryRewriteServiceTest {
    private final QueryRewriteService service = new QueryRewriteService();

    @Test
    void standaloneResumeFactQuestionIsNotPollutedByPreviousTopic() {
        List<ChatMessage> recent = List.of(new ChatMessage("m-1", "user", "介绍一下他的项目经历", 8, false, Map.of(), Instant.now()));

        String rewritten = service.rewrite("电话是多少？", recent, "之前在聊项目经历");

        assertEquals("电话是多少？", rewritten);
    }

    @Test
    void shortFollowUpUsesLatestUserTopic() {
        List<ChatMessage> recent = List.of(new ChatMessage("m-1", "user", "Redis 缓存怎么设计？", 10, false, Map.of(), Instant.now()));

        String rewritten = service.rewrite("有什么风险？", recent, "");

        assertTrue(rewritten.contains("Redis 缓存怎么设计？"));
        assertTrue(rewritten.contains("当前追问：有什么风险？"));
    }
}
