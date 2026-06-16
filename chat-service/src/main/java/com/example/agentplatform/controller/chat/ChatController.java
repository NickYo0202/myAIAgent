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

import com.example.agentplatform.common.web.ApiResponse;

import org.springframework.http.MediaType;

import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.time.Instant;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@RestController
@RequestMapping("/api/chat")

public class ChatController {
    private final ChatMemoryStore memoryStore;
    private final Map<String, ChatSession> sessions;
    private final QueryRewriteService queryRewriteService;
    private final QueryRewriteMetrics queryRewriteMetrics;
    private final KnowledgeAnswerRouter knowledgeAnswerRouter = new KnowledgeAnswerRouter();
    private final MemoryService memoryService;
    private final LongTermMemoryService longTermMemoryService;
    private final ChatRedisCache redisCache;
    private final ChatSessionLock sessionLock;

    public ChatController(LongTermMemoryService longTermMemoryService, ChatMemoryStore memoryStore, ChatRedisCache redisCache, ChatSessionLock sessionLock,
                          QueryRewriteService queryRewriteService, QueryRewriteMetrics queryRewriteMetrics) {
        this.longTermMemoryService = longTermMemoryService;
        this.memoryStore = memoryStore;
        this.sessions = new ConcurrentHashMap<>(memoryStore.loadSessions());
        this.memoryService = new MemoryService(memoryStore, sessions);
        this.redisCache = redisCache;
        this.sessionLock = sessionLock;
        this.queryRewriteService = queryRewriteService;
        this.queryRewriteMetrics = queryRewriteMetrics;
    }

    @PostMapping("/session")
    public ApiResponse<ChatSession> createSession(@RequestBody(required = false) CreateSessionRequest request) {
        String id = UUID.randomUUID().toString();
        String title = request == null || request.title() == null ? "New Chat" : request.title();
        ChatSession session = new ChatSession(id, title, "", Instant.now(), Instant.now(), new ArrayList<>());
        sessions.put(id, session);
        memoryStore.saveSessions(sessions);
        redisCache.saveSession(session, recentMessages(session, 10));
        return ApiResponse.success(session);
    }

    @PostMapping("/send")
    public ApiResponse<ChatMessage> send(@RequestBody SendMessageRequest request) {
        ChatSession session = session(request.sessionId(), "Recovered Chat");
        // 会话级锁只保护同一 session 的并发生成，Redis 不可用时锁实现会 fail-open，主聊天链路仍然可用。
        ChatLockAttempt lock = sessionLock.tryLock(session.id());
        if (lock.conflict()) {
            return ApiResponse.failure("当前会话正在生成中，请稍后再试");
        }
        try {
            redisCache.markGenerating(session.id());
            ChatMessage userMessage = new ChatMessage(UUID.randomUUID().toString(), "user", request.content(), estimateTokens(request.content()), false, Map.of(), Instant.now());
            session.messages().add(userMessage);
            List<ChatMessage> recent = recentMessages(session, 10);
            QueryRewriteResult rewriteResult = queryRewriteService.rewriteDetailed(request.content(), recent, session.summary());
            String rewrittenQuery = rewriteResult.rewrittenQuery();
            List<LongTermMemoryHit> memories = longTermMemoryService.search(rewrittenQuery, 5, 0.70);
            String memoryContext = longTermMemoryService.buildPromptContext(memories);
            // 对话回答优先走知识库；知识库没有依据时才使用长期记忆或拒答，避免模型自由发挥。
            KnowledgeAnswerResult answerResult = knowledgeAnswerRouter.answerDetailed(request.content(), rewrittenQuery, session.summary(), recent, memoryContext);
            queryRewriteMetrics.recordRetrieval(rewriteResult, answerResult.ragHit());
            String answer = answerResult.answer();
            ChatMessage assistantMessage = new ChatMessage(UUID.randomUUID().toString(), "assistant", answer, estimateTokens(answer), false, Map.of("rewrittenQuery", rewrittenQuery), Instant.now());
            session.messages().add(assistantMessage);
            ChatSession updated = updateSession(session, memoryService.updateSummaryIfNeeded(session));
            longTermMemoryService.captureAfterChat(updated, userMessage.id(), request.content(), answer);
            memoryStore.saveSessions(sessions);
            redisCache.saveSession(updated, recentMessages(updated, 10));
            return ApiResponse.success(assistantMessage);
        } finally {
            lock.lock().ifPresent(item -> {
                try {
                    if (item.isHeldByCurrentThread()) {
                        item.unlock();
                    }
                } catch (Exception ignored) {
                }
            });
        }
    }

    @GetMapping("/session/{sessionId}/state")
    public ApiResponse<Map<String, Object>> state(@PathVariable("sessionId") String sessionId) {
        return ApiResponse.success(redisCache.state(sessionId).orElseGet(() -> Map.of("status", "UNKNOWN")));
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> stream(@RequestParam String sessionId, @RequestParam String content,
                        @RequestParam(defaultValue = "deepseek") String model) {
        ChatSession session = session(sessionId, "Stream Chat");
        String rewrittenQuery = queryRewriteService.rewrite(content, recentMessages(session, 10), session.summary());
        List<LongTermMemoryHit> memories = longTermMemoryService.search(rewrittenQuery, 5, 0.70);
        String answer = knowledgeAnswerRouter.answer(content, rewrittenQuery, session.summary(), recentMessages(session, 10), longTermMemoryService.buildPromptContext(memories));
        return Flux.fromArray(answer.split(" "))
                .delayElements(Duration.ofMillis(80))
                .map(token -> "data: " + token + "\n\n")
                .concatWithValues("data: [DONE]\n\n");
    }

    private ChatSession session(String sessionId, String fallbackTitle) {
        String id = sessionId == null || sessionId.isBlank() ? UUID.randomUUID().toString() : sessionId;
        return sessions.computeIfAbsent(id, key -> new ChatSession(key, fallbackTitle, "", Instant.now(), Instant.now(), new ArrayList<>()));
    }

    private List<ChatMessage> recentMessages(ChatSession session, int limit) {
        int from = Math.max(0, session.messages().size() - limit);
        return new ArrayList<>(session.messages().subList(from, session.messages().size()));
    }

    private ChatSession updateSession(ChatSession session, String summary) {
        ChatSession updated = new ChatSession(session.id(), session.title(), summary, session.createTime(), Instant.now(), session.messages());
        sessions.put(session.id(), updated);
        return updated;
    }

    private int estimateTokens(String text) {
        return text == null || text.isBlank() ? 0 : Math.max(1, text.length() / 2);
    }

    private String buildPrompt(ChatSession session, String current) {
        int from = Math.max(0, session.messages().size() - 8);
        StringBuilder prompt = new StringBuilder("You are an enterprise AI assistant.\n");
        session.messages().subList(from, session.messages().size())
                .forEach(message -> prompt.append(message.role()).append(": ").append(message.content()).append('\n'));
        return prompt.append("user: ").append(current).toString();
    }

    private String buildPrompt(ChatSession session) {
        int from = Math.max(0, session.messages().size() - 8);
        StringBuilder prompt = new StringBuilder("You are an enterprise AI assistant.\n");
        session.messages().subList(from, session.messages().size())
                .forEach(message -> prompt.append(message.role()).append(": ").append(message.content()).append('\n'));
        return prompt.toString();
    }
}
