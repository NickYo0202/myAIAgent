package com.example.agentplatform.service.chat;

import com.example.agentplatform.controller.chat.*;
import com.example.agentplatform.service.chat.*;
import com.example.agentplatform.domain.chat.*;
import com.example.agentplatform.dao.chat.*;
import com.example.agentplatform.util.chat.*;
import com.example.agentplatform.util.chat.client.*;
import com.example.agentplatform.util.chat.embedding.*;
import com.example.agentplatform.util.chat.redis.*;
import com.example.agentplatform.util.chat.vector.*;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class QueryRewriteServiceTest {
    @Test
    void standaloneFactQuestionIsNotRewritten() {
        QueryRewriteService service = service(new FakeLlmClient());
        List<ChatMessage> recent = List.of(new ChatMessage("m-1", "user", "介绍一下他的项目经历", 8, false, Map.of(), Instant.now()));

        QueryRewriteResult result = service.rewriteDetailed("电话是多少？", recent, "之前在聊项目经历");

        assertEquals("电话是多少？", result.rewrittenQuery());
        assertFalse(result.changed());
        assertEquals("skipped", result.strategy());
    }

    @Test
    void pronounAndContinuationQuestionsUseLlmRewrite() {
        FakeLlmClient client = new FakeLlmClient();
        client.add("deepseek", new QueryRewriteModelResult("这个有什么风险？", "Redis 缓存方案有什么风险？", true, 0.86, "补全指代"));
        QueryRewriteService service = service(client);
        List<ChatMessage> recent = List.of(new ChatMessage("m-1", "user", "Redis 缓存怎么设计？", 10, false, Map.of(), Instant.now()));

        QueryRewriteResult result = service.rewriteDetailed("这个有什么风险？", recent, "");

        assertEquals("Redis 缓存方案有什么风险？", result.rewrittenQuery());
        assertTrue(result.changed());
        assertEquals("llm:deepseek", result.strategy());
        assertEquals(0.86, result.confidence(), 0.001);
    }

    @Test
    void validLlmJsonUsesRewrittenQuery() {
        QueryRewriteLlmHttpClient parser = new QueryRewriteLlmHttpClient(new QueryRewriteProperties());

        Optional<QueryRewriteModelResult> result = parser.parseModelContent("""
                {"originalQuery":"继续","rewrittenQuery":"继续介绍 Redis 缓存方案","changed":true,"confidence":0.91,"reason":"短追问补全上下文"}
                """);

        assertTrue(result.isPresent());
        assertEquals("继续介绍 Redis 缓存方案", result.get().rewrittenQuery());
        assertTrue(result.get().changed());
    }

    @Test
    void tooLongOrOffTopicLlmRewriteFallsBackToOriginalQuery() {
        FakeLlmClient client = new FakeLlmClient();
        client.add("deepseek", new QueryRewriteModelResult("继续", "请详细分析 Kubernetes 集群成本治理、FinOps、云厂商账单和采购流程", true, 0.90, "偏题扩写"));
        QueryRewriteProperties properties = new QueryRewriteProperties();
        properties.setMaxRewrittenLength(20);
        QueryRewriteService service = new QueryRewriteService(properties, client, new QueryRewriteMetrics());
        List<ChatMessage> recent = List.of(new ChatMessage("m-1", "user", "Redis 缓存怎么设计？", 10, false, Map.of(), Instant.now()));

        QueryRewriteResult result = service.rewriteDetailed("继续", recent, "");

        assertEquals("继续", result.rewrittenQuery());
        assertFalse(result.changed());
        assertEquals("fallback:original", result.strategy());
    }

    @Test
    void deepseekFailureFallsBackToQwen() {
        FakeLlmClient client = new FakeLlmClient();
        client.add("qwen", new QueryRewriteModelResult("那个怎么做？", "Redis 缓存怎么做？", true, 0.82, "DeepSeek 不可用时降级"));
        QueryRewriteService service = service(client);
        List<ChatMessage> recent = List.of(new ChatMessage("m-1", "user", "Redis 缓存怎么设计？", 10, false, Map.of(), Instant.now()));

        QueryRewriteResult result = service.rewriteDetailed("那个怎么做？", recent, "");

        assertEquals("Redis 缓存怎么做？", result.rewrittenQuery());
        assertEquals("llm:qwen", result.strategy());
    }

    @Test
    void bothModelsFailureFallsBackToRuleRewrite() {
        QueryRewriteService service = service(new FakeLlmClient());
        List<ChatMessage> recent = List.of(new ChatMessage("m-1", "user", "Redis 缓存怎么设计？", 10, false, Map.of(), Instant.now()));

        QueryRewriteResult result = service.rewriteDetailed("刚才有什么风险？", recent, "");

        assertTrue(result.rewrittenQuery().contains("Redis 缓存怎么设计？"));
        assertTrue(result.rewrittenQuery().contains("当前追问：刚才有什么风险？"));
        assertEquals("fallback:rule", result.strategy());
    }

    @Test
    void metricsAccumulateRewriteAndRetrievalResults() {
        QueryRewriteMetrics metrics = new QueryRewriteMetrics();
        FakeLlmClient client = new FakeLlmClient();
        client.add("deepseek", new QueryRewriteModelResult("继续", "继续介绍 Redis 缓存方案", true, 0.81, "短追问"));
        QueryRewriteService service = new QueryRewriteService(new QueryRewriteProperties(), client, metrics);
        List<ChatMessage> recent = List.of(new ChatMessage("m-1", "user", "Redis 缓存怎么设计？", 10, false, Map.of(), Instant.now()));

        QueryRewriteResult changed = service.rewriteDetailed("继续", recent, "");
        service.rewriteDetailed("电话是多少？", recent, "");
        metrics.recordRetrieval(changed, true);

        Map<String, Object> snapshot = metrics.snapshot();
        assertEquals(2L, snapshot.get("rewrite_total"));
        assertEquals(1L, snapshot.get("rewrite_changed_total"));
        assertEquals(1L, snapshot.get("rewrite_skipped_total"));
        assertEquals(1L, snapshot.get("rewrite_hit_total"));
        assertEquals(1.0, (Double) snapshot.get("rewrite_hit_rate"), 0.001);
        assertEquals(1.0, (Double) snapshot.get("retrieval_success_rate"), 0.001);
    }

    private QueryRewriteService service(FakeLlmClient client) {
        return new QueryRewriteService(new QueryRewriteProperties(), client, new QueryRewriteMetrics());
    }

    private static final class FakeLlmClient implements QueryRewriteLlmClient {
        private final List<QueryRewriteModelResult> results = new ArrayList<>();
        private final List<String> providers = new ArrayList<>();

        void add(String provider, QueryRewriteModelResult result) {
            providers.add(provider);
            results.add(result);
        }

        @Override
        public Optional<QueryRewriteModelResult> rewrite(String provider, String userQuery, List<ChatMessage> recentMessages, String summary) {
            for (int i = 0; i < providers.size(); i++) {
                if (providers.get(i).equals(provider)) {
                    return Optional.of(results.get(i));
                }
            }
            return Optional.empty();
        }
    }
}
