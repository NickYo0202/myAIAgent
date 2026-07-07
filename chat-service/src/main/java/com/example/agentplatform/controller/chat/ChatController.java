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
import com.example.agentplatform.common.auth.CurrentUser;
import com.example.agentplatform.config.chat.CurrentUserExchange;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.http.HttpStatus;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;

import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;

import java.time.Instant;
import java.time.Duration;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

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
    private final ModelStreamService modelStreamService;
    private final ChatStreamReplayBuffer replayBuffer;
    private final ChatStreamRegistry streamRegistry;
    private final HttpClient httpClient = HttpClient.newHttpClient();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final String ragBaseUrl = System.getenv().getOrDefault("RAG_BASE_URL", "http://rag-service:8083/api/rag").trim();

    public ChatController(LongTermMemoryService longTermMemoryService, ChatMemoryStore memoryStore, ChatRedisCache redisCache,
                          ChatSessionLock sessionLock, QueryRewriteService queryRewriteService, QueryRewriteMetrics queryRewriteMetrics,
                          ModelStreamService modelStreamService, ChatStreamReplayBuffer replayBuffer, ChatStreamRegistry streamRegistry) {
        this.longTermMemoryService = longTermMemoryService;
        this.memoryStore = memoryStore;
        this.sessions = new ConcurrentHashMap<>(memoryStore.loadSessions());
        this.memoryService = new MemoryService(memoryStore, sessions);
        this.redisCache = redisCache;
        this.sessionLock = sessionLock;
        this.queryRewriteService = queryRewriteService;
        this.queryRewriteMetrics = queryRewriteMetrics;
        this.modelStreamService = modelStreamService;
        this.replayBuffer = replayBuffer;
        this.streamRegistry = streamRegistry;
    }

    @PostMapping("/session")
    public ApiResponse<ChatSession> createSession(@RequestBody(required = false) CreateSessionRequest request, ServerWebExchange exchange) {
        CurrentUser currentUser = currentUser(exchange);
        String id = UUID.randomUUID().toString();
        String title = request == null || request.title() == null ? "New Chat" : request.title();
        ChatSession session = new ChatSession(id, title, "", Instant.now(), Instant.now(), new ArrayList<>(), currentUser.userId());
        sessions.put(id, session);
        memoryStore.saveSessions(sessions);
        redisCache.saveSession(session, recentMessages(session, 10));
        return ApiResponse.success(session);
    }

    @PostMapping("/send")
    public ApiResponse<ChatMessage> send(@RequestBody SendMessageRequest request, ServerWebExchange exchange) {
        CurrentUser currentUser = currentUser(exchange);
        ChatSession session = session(request.sessionId(), "Recovered Chat", currentUser);
        ChatSessionLease lease = sessionLock.tryLease(session.id());
        if (lease.conflict()) {
            return ApiResponse.failure("当前会话正在生成中，请稍后再试");
        }
        try {
            redisCache.markGenerating(session.id());
            ChatMessage userMessage = new ChatMessage(UUID.randomUUID().toString(), "user", request.content(), estimateTokens(request.content()), false, Map.of(), Instant.now());
            session.messages().add(userMessage);
            List<ChatMessage> recent = recentMessages(session, 10);
            QueryRewriteResult rewriteResult = queryRewriteService.rewriteDetailed(request.content(), recent, session.summary());
            String rewrittenQuery = rewriteResult.rewrittenQuery();
            List<LongTermMemoryHit> memories = longTermMemoryService.search(rewrittenQuery, 5, 0.70, currentUser.userId());
            String memoryContext = longTermMemoryService.buildPromptContext(memories, currentUser.userId());
            // 对话回答优先走知识库；知识库没有依据时才使用长期记忆或拒答，避免模型自由发挥。
            KnowledgeAnswerResult answerResult = knowledgeAnswerRouter.answerDetailed(request.content(), rewrittenQuery, session.summary(), recent, memoryContext, authorization(exchange));
            queryRewriteMetrics.recordRetrieval(rewriteResult, answerResult.ragHit());
            String answer = answerResult.answer();
            ChatMessage assistantMessage = new ChatMessage(UUID.randomUUID().toString(), "assistant", answer, estimateTokens(answer), false, Map.of("rewrittenQuery", rewrittenQuery), Instant.now());
            session.messages().add(assistantMessage);
            ChatSession updated = updateSession(session, memoryService.updateSummaryIfNeeded(session));
            longTermMemoryService.captureAfterChat(updated, userMessage.id(), request.content(), answer, currentUser.userId());
            memoryStore.saveSessions(sessions);
            redisCache.saveSession(updated, recentMessages(updated, 10));
            return ApiResponse.success(assistantMessage);
        } finally {
            lease.release();
        }
    }

    @GetMapping("/session/{sessionId}/state")
    public ApiResponse<Map<String, Object>> state(@PathVariable("sessionId") String sessionId, ServerWebExchange exchange) {
        CurrentUser currentUser = currentUser(exchange);
        ChatSession session = sessions.get(sessionId);
        if (session == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "session not found");
        }
        assertSessionOwner(session, currentUser);
        return ApiResponse.success(redisCache.state(sessionId).orElseGet(() -> Map.of("status", "UNKNOWN")));
    }

    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<Map<String, Object>>> stream(@RequestBody ChatStreamRequest request, ServerWebExchange exchange) {
        CurrentUser currentUser = currentUser(exchange);
        boolean clientProvidedStreamId = request.streamId() != null && !request.streamId().isBlank();
        String streamId = clientProvidedStreamId ? request.streamId() : UUID.randomUUID().toString();
        if (request.lastEventId() != null) {
            assertStreamOwner(streamId, currentUser);
            return Flux.fromIterable(replayBuffer.replayOrError(streamId, request.lastEventId()))
                    .map(this::toSse);
        }
        ChatSession session = session(request.sessionId(), "Stream Chat", currentUser);
        ChatSessionLease lease = sessionLock.tryLease(session.id());
        if (lease.conflict()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "当前会话正在生成中，请稍后再试");
        }
        boolean ownerReserved = false;
        boolean activeRegistered = false;
        try {
            reserveStreamOwner(streamId, currentUser);
            ownerReserved = true;
            ChatMessage userMessage = new ChatMessage(UUID.randomUUID().toString(), "user", request.content(), estimateTokens(request.content()), false, Map.of(), Instant.now());
            ActiveChatStream active = new ActiveChatStream(session.id(), currentUser.userId(), userMessage.id(), new StringBuilder(), new AtomicBoolean(false), new AtomicBoolean(false), new ConcurrentHashMap<>());
            if (!streamRegistry.register(streamId, active)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "stream already exists");
            }
            activeRegistered = true;
            session.messages().add(userMessage);
            List<ChatMessage> recent = recentMessages(session, 10);
            QueryRewriteResult rewriteResult = queryRewriteService.rewriteDetailed(request.content(), recent, session.summary());
            String rewrittenQuery = rewriteResult.rewrittenQuery();
            List<LongTermMemoryHit> memories = longTermMemoryService.search(rewrittenQuery, 5, 0.70, currentUser.userId());
            String memoryContext = longTermMemoryService.buildPromptContext(memories, currentUser.userId());
            List<Map<String, Object>> chunks = retrieveKnowledge(request.sessionId(), request.content(), rewrittenQuery, authorization(exchange));
            queryRewriteMetrics.recordRetrieval(rewriteResult, !chunks.isEmpty());
            redisCache.markGenerating(session.id());

            Flux<ChatStreamEvent> events = chunks.isEmpty()
                    ? unknownStream()
                    : modelStreamService.stream(request.model(), buildGroundedPrompt(request.content(), rewrittenQuery, session.summary(), recent, memoryContext, chunks), streamId);

            return events
                    .takeUntilOther(cancelSignal(streamId, active))
                    .onErrorResume(error -> Flux.just(new ChatStreamEvent(nextReplayId(streamId), ChatStreamEventType.ERROR, Map.of("message", error.getMessage()))))
                    .doOnNext(event -> {
                        lease.refresh();
                        handleStreamEvent(streamId, active, event);
                    })
                    .doOnCancel(() -> active.cancelled().set(true))
                    .doFinally(signalType -> {
                        try {
                            finishStream(streamId, session, active);
                        } finally {
                            lease.release();
                        }
                    })
                    .map(this::toSse);
        } catch (RuntimeException | Error exception) {
            if (activeRegistered) {
                streamRegistry.removeActive(streamId);
            }
            if (ownerReserved) {
                replayBuffer.releaseOwner(streamId, currentUser.userId());
            }
            lease.release();
            throw exception;
        }
    }

    @PostMapping("/stream/{streamId}/cancel")
    public ApiResponse<Map<String, Object>> cancel(@PathVariable("streamId") String streamId, ServerWebExchange exchange) {
        CurrentUser currentUser = currentUser(exchange);
        assertStreamOwner(streamId, currentUser);
        streamRegistry.active(streamId).ifPresent(active -> active.cancelled().set(true));
        replayBuffer.cancel(streamId);
        modelStreamService.cancel(streamId);
        return ApiResponse.success(Map.of("streamId", streamId, "status", "cancelled"));
    }


    private Flux<Long> cancelSignal(String streamId, ActiveChatStream active) {
        return Flux.interval(Duration.ofMillis(250))
                .filter(ignored -> active.cancelled().get() || replayBuffer.isCancelled(streamId))
                .next()
                .doOnNext(ignored -> active.cancelled().set(true))
                .flux();
    }

    private ChatSession session(String sessionId, String fallbackTitle, CurrentUser currentUser) {
        String id = sessionId == null || sessionId.isBlank() ? UUID.randomUUID().toString() : sessionId;
        ChatSession session = sessions.computeIfAbsent(id, key -> new ChatSession(key, fallbackTitle, "", Instant.now(), Instant.now(), new ArrayList<>(), currentUser.userId()));
        assertSessionOwner(session, currentUser);
        return session;
    }

    private List<ChatMessage> recentMessages(ChatSession session, int limit) {
        int from = Math.max(0, session.messages().size() - limit);
        return new ArrayList<>(session.messages().subList(from, session.messages().size()));
    }

    private ChatSession updateSession(ChatSession session, String summary) {
        ChatSession updated = new ChatSession(session.id(), session.title(), summary, session.createTime(), Instant.now(), session.messages(), session.userId());
        sessions.put(session.id(), updated);
        return updated;
    }

    private int estimateTokens(String text) {
        return text == null || text.isBlank() ? 0 : Math.max(1, text.length() / 2);
    }

    private Flux<ChatStreamEvent> unknownStream() {
        return Flux.just(
                new ChatStreamEvent(1, ChatStreamEventType.META, Map.of("provider", "local", "model", "unknown-refusal")),
                new ChatStreamEvent(2, ChatStreamEventType.TOKEN, Map.of("content", "不知道。当前知识库中没有找到可回答这个问题的依据。")),
                new ChatStreamEvent(3, ChatStreamEventType.METRICS, Map.of("tokenCount", 1, "elapsedMs", 0, "ttftMs", 0)),
                new ChatStreamEvent(4, ChatStreamEventType.DONE, Map.of())
        );
    }

    private void handleStreamEvent(String streamId, ActiveChatStream active, ChatStreamEvent event) {
        replayBuffer.append(streamId, event);
        if (event.type() == ChatStreamEventType.TOKEN) {
            Object content = event.data().get("content");
            if (content instanceof String text) {
                active.answer().append(text);
            }
        }
        if (event.type() == ChatStreamEventType.METRICS) {
            active.metrics().putAll(event.data());
        }
    }

    private void finishStream(String streamId, ChatSession session, ActiveChatStream active) {
        if (!active.saved().compareAndSet(false, true)) {
            streamRegistry.removeActive(streamId);
            return;
        }
        try {
            String answer = active.answer().toString();
            String status = active.cancelled().get() ? "cancelled" : "completed";
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("streamId", streamId);
            metadata.put("streamStatus", status);
            metadata.putAll(active.metrics());
            ChatMessage assistantMessage = new ChatMessage(UUID.randomUUID().toString(), "assistant", answer, estimateTokens(answer), false, metadata, Instant.now());
            session.messages().add(assistantMessage);
            ChatSession updated = updateSession(session, memoryService.updateSummaryIfNeeded(session));
            longTermMemoryService.captureAfterChat(updated, active.userMessageId(), lastUserContent(session), answer, active.userId());
            memoryStore.saveSessions(sessions);
            redisCache.saveSession(updated, recentMessages(updated, 10));
        } finally {
            streamRegistry.removeActive(streamId);
        }
    }

    private String lastUserContent(ChatSession session) {
        for (int i = session.messages().size() - 1; i >= 0; i--) {
            ChatMessage message = session.messages().get(i);
            if ("user".equals(message.role())) {
                return message.content();
            }
        }
        return "";
    }

    private ServerSentEvent<Map<String, Object>> toSse(ChatStreamEvent event) {
        return ServerSentEvent.<Map<String, Object>>builder(event.data())
                .id(Long.toString(event.id()))
                .event(event.type().eventName())
                .build();
    }

    private long nextReplayId(String streamId) {
        List<ChatStreamEvent> events = replayBuffer.replay(streamId, 0);
        return events.isEmpty() ? 1 : events.get(events.size() - 1).id() + 1;
    }

    private List<Map<String, Object>> retrieveKnowledge(String sessionId, String originalQuery, String rewrittenQuery, String authorizationHeader) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("kbId", "default");
        body.put("sessionId", sessionId);
        body.put("originalQuery", originalQuery);
        body.put("rewrittenQuery", rewrittenQuery == null || rewrittenQuery.isBlank() ? originalQuery : rewrittenQuery);
        body.put("vectorTopN", 20);
        body.put("keywordTopN", 20);
        body.put("finalTopK", 5);
        try {
            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(normalizeBaseUrl(ragBaseUrl) + "/retrieve"))
                    .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)));
            if (authorizationHeader != null && !authorizationHeader.isBlank()) {
                requestBuilder.header("Authorization", authorizationHeader);
            }
            HttpRequest request = requestBuilder.build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                return List.of();
            }
            Map<String, Object> payload = objectMapper.readValue(response.body(), new TypeReference<>() {});
            if (!(payload.get("code") instanceof Number code) || code.intValue() != 0 || !(payload.get("data") instanceof List<?> data)) {
                return List.of();
            }
            List<Map<String, Object>> chunks = new ArrayList<>();
            for (Object item : data) {
                if (item instanceof Map<?, ?> map && map.get("content") instanceof String content && !content.isBlank()) {
                    Map<String, Object> chunk = new LinkedHashMap<>();
                    map.forEach((key, value) -> chunk.put(String.valueOf(key), value));
                    chunks.add(chunk);
                }
            }
            return chunks;
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private String buildGroundedPrompt(String originalQuestion, String rewrittenQuery, String summary, List<ChatMessage> recentMessages,
                                       String memoryContext, List<Map<String, Object>> chunks) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("请只根据【知识库上下文】回答问题。上下文没有依据时，只回答“不知道”。\n");
        if (summary != null && !summary.isBlank()) {
            prompt.append("\n【会话摘要】\n").append(summary).append('\n');
        }
        if (memoryContext != null && !memoryContext.isBlank()) {
            prompt.append("\n【长期记忆】\n").append(memoryContext).append('\n');
        }
        if (recentMessages != null && !recentMessages.isEmpty()) {
            prompt.append("\n【最近消息】\n");
            recentMessages.stream().limit(8).forEach(message -> prompt.append(message.role()).append(": ").append(message.content()).append('\n'));
        }
        prompt.append("\n【知识库上下文】\n");
        for (int i = 0; i < chunks.size(); i++) {
            Map<String, Object> chunk = chunks.get(i);
            prompt.append("[").append(i + 1).append("] ")
                    .append(String.valueOf(chunk.getOrDefault("source", "unknown")))
                    .append(" #").append(String.valueOf(chunk.getOrDefault("chunkIndex", i)))
                    .append('\n')
                    .append(String.valueOf(chunk.get("content")))
                    .append('\n');
        }
        prompt.append("\n【用户原问题】\n").append(originalQuestion == null ? "" : originalQuestion);
        prompt.append("\n【改写后问题】\n").append(rewrittenQuery == null || rewrittenQuery.isBlank() ? originalQuestion : rewrittenQuery);
        return prompt.toString();
    }

    private String normalizeBaseUrl(String baseUrl) {
        return baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    }

    private String authorization(ServerWebExchange exchange) {
        return exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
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

    private CurrentUser currentUser(ServerWebExchange exchange) {
        return CurrentUserExchange.required(exchange);
    }

    private void assertSessionOwner(ChatSession session, CurrentUser currentUser) {
        if (session.userId() == null || session.userId().isBlank() || !session.userId().equals(currentUser.userId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "forbidden");
        }
    }

    private void assertStreamOwner(String streamId, CurrentUser currentUser) {
        String owner = streamRegistry.owner(streamId)
                .or(() -> replayBuffer.owner(streamId))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "stream not found"));
        if (!owner.equals(currentUser.userId()) && !currentUser.isAdmin()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "forbidden");
        }
    }

    private void reserveStreamOwner(String streamId, CurrentUser currentUser) {
        Optional<String> existingOwner = streamRegistry.owner(streamId).or(() -> replayBuffer.owner(streamId));
        if (existingOwner.isPresent()) {
            if (!existingOwner.get().equals(currentUser.userId()) && !currentUser.isAdmin()) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "forbidden");
            }
            throw new ResponseStatusException(HttpStatus.CONFLICT, "stream already exists");
        }
        if (replayBuffer.streamExists(streamId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "stream already exists");
        }
        if (!replayBuffer.reserveOwner(streamId, currentUser.userId())) {
            Optional<String> reservedOwner = streamRegistry.owner(streamId).or(() -> replayBuffer.owner(streamId));
            if (reservedOwner.isPresent() && !reservedOwner.get().equals(currentUser.userId()) && !currentUser.isAdmin()) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "forbidden");
            }
            throw new ResponseStatusException(HttpStatus.CONFLICT, "stream already exists");
        }
    }

}
