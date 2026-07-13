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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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
    private static final Logger log = LoggerFactory.getLogger(ChatController.class);
    private final ChatPersistenceRepository persistenceRepository;
    private final RecentMessageCache recentMessageCache;
    private final QueryRewriteService queryRewriteService;
    private final QueryRewriteMetrics queryRewriteMetrics;
    private final KnowledgeAnswerRouter knowledgeAnswerRouter = new KnowledgeAnswerRouter();
    private final LongTermMemoryService longTermMemoryService;
    private final ChatRedisCache redisCache;
    private final ChatSessionLock sessionLock;
    private final ModelStreamService modelStreamService;
    private final ChatStreamReplayBuffer replayBuffer;
    private final ChatStreamRegistry streamRegistry;
    private final StreamingPersistenceCoordinator streamingPersistenceCoordinator;
    private final ChatSummaryTaskPublisher summaryTaskPublisher;
    private final HttpClient httpClient = HttpClient.newHttpClient();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final String ragBaseUrl = System.getenv().getOrDefault("RAG_BASE_URL", "http://rag-service:8083/api/rag").trim();

    public ChatController(LongTermMemoryService longTermMemoryService, ChatPersistenceRepository persistenceRepository,
                          RecentMessageCache recentMessageCache, ChatRedisCache redisCache,
                          ChatSessionLock sessionLock, QueryRewriteService queryRewriteService, QueryRewriteMetrics queryRewriteMetrics,
                          ModelStreamService modelStreamService, ChatStreamReplayBuffer replayBuffer, ChatStreamRegistry streamRegistry,
                          StreamingPersistenceCoordinator streamingPersistenceCoordinator,
                          ChatSummaryTaskPublisher summaryTaskPublisher) {
        this.longTermMemoryService = longTermMemoryService;
        this.persistenceRepository = persistenceRepository;
        this.recentMessageCache = recentMessageCache;
        this.redisCache = redisCache;
        this.sessionLock = sessionLock;
        this.queryRewriteService = queryRewriteService;
        this.queryRewriteMetrics = queryRewriteMetrics;
        this.modelStreamService = modelStreamService;
        this.replayBuffer = replayBuffer;
        this.streamRegistry = streamRegistry;
        this.streamingPersistenceCoordinator = streamingPersistenceCoordinator;
        this.summaryTaskPublisher = summaryTaskPublisher;
    }

    @PostMapping("/session")
    public ApiResponse<ChatSession> createSession(@RequestBody(required = false) CreateSessionRequest request, ServerWebExchange exchange) {
        CurrentUser currentUser = currentUser(exchange);
        String id = UUID.randomUUID().toString();
        String title = request == null || request.title() == null ? "New Chat" : request.title();
        ChatSessionState state = persistenceRepository.ensureSession(id, title, currentUser.userId());
        ChatSession session = snapshot(state, List.of());
        redisCache.saveSession(session);
        return ApiResponse.success(session);
    }

    @PostMapping("/send")
    public ApiResponse<ChatMessage> send(@RequestBody SendMessageRequest request, ServerWebExchange exchange) {
        CurrentUser currentUser = currentUser(exchange);
        ChatSessionState state = session(request.sessionId(), "Recovered Chat", currentUser);
        Optional<ChatMessage> replayUser = persistenceRepository.findMessageByClientId(
                state.id(), request.clientMessageId());
        if (replayUser.isPresent()) {
            Optional<ChatMessage> replayReply = persistenceRepository.findReplyToMessage(replayUser.get().id());
            if (replayReply.isPresent()) {
                if ("GENERATING".equals(replayReply.get().status())) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "message is still generating");
                }
                return ApiResponse.success(replayReply.get());
            }
        }
        ChatSessionLease lease = sessionLock.tryLease(state.id());
        if (lease.conflict()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "当前会话正在生成中，请稍后再试");
        }
        try {
            redisCache.markGenerating(state.id());
            ChatMessage userMessage = persistenceRepository.appendCompleted(new AppendChatMessageCommand(
                    state.id(), currentUser.userId(), "user", request.content(), estimateTokens(request.content()),
                    request.clientMessageId(), null, Map.of(), Instant.now()));
            Optional<ChatMessage> existingReply = persistenceRepository.findReplyToMessage(userMessage.id());
            if (existingReply.isPresent()) {
                if ("GENERATING".equals(existingReply.get().status())) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "message is still generating");
                }
                return ApiResponse.success(existingReply.get());
            }
            recentMessageCache.append(state.id(), userMessage);
            long userTail = Math.max(state.lastMessageSequence(), userMessage.sequenceNo());
            List<ChatMessage> recent = recentMessageCache.getOrLoad(state.id(), userTail,
                    () -> persistenceRepository.recentMessages(state.id(), 20));
            QueryRewriteResult rewriteResult = queryRewriteService.rewriteDetailed(request.content(), recent, state.summary());
            String rewrittenQuery = rewriteResult.rewrittenQuery();
            List<LongTermMemoryHit> memories = longTermMemoryService.search(rewrittenQuery, 5, 0.70, currentUser.userId());
            String memoryContext = longTermMemoryService.buildPromptContext(memories, currentUser.userId());
            // 对话回答优先走知识库；知识库没有依据时才使用长期记忆或拒答，避免模型自由发挥。
            KnowledgeAnswerResult answerResult = knowledgeAnswerRouter.answerDetailed(request.content(), rewrittenQuery, state.summary(), recent, memoryContext, authorization(exchange));
            queryRewriteMetrics.recordRetrieval(rewriteResult, answerResult.ragHit());
            String answer = answerResult.answer();
            ChatMessage assistantMessage = persistenceRepository.appendCompleted(new AppendChatMessageCommand(
                    state.id(), currentUser.userId(), "assistant", answer, estimateTokens(answer), null,
                    userMessage.id(), Map.of("rewrittenQuery", rewrittenQuery), Instant.now()));
            recentMessageCache.append(state.id(), assistantMessage);
            List<ChatMessage> updatedMessages = new ArrayList<>(recent);
            if (updatedMessages.stream().noneMatch(message -> message.id().equals(assistantMessage.id()))) {
                updatedMessages.add(assistantMessage);
            }
            ChatSession updated = snapshot(state, updatedMessages);
            longTermMemoryService.captureAfterChat(updated, userMessage.id(), request.content(), answer, currentUser.userId());
            redisCache.saveSession(updated);
            summaryTaskPublisher.requestIfEligible(state.id());
            return ApiResponse.success(assistantMessage);
        } finally {
            redisCache.markIdle(state.id());
            lease.release();
        }
    }

    @GetMapping("/session/{sessionId}/state")
    public ApiResponse<Map<String, Object>> state(@PathVariable("sessionId") String sessionId, ServerWebExchange exchange) {
        CurrentUser currentUser = currentUser(exchange);
        ChatSessionState state = persistenceRepository.findSession(sessionId).orElse(null);
        if (state == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "session not found");
        }
        assertSessionOwner(state, currentUser);
        return ApiResponse.success(redisCache.state(sessionId).orElseGet(() -> Map.of("status", "UNKNOWN")));
    }

    @GetMapping("/session/{sessionId}/messages")
    public ApiResponse<ChatMessagePage> messages(@PathVariable("sessionId") String sessionId,
                                                  @RequestParam(value = "beforeSequence", required = false) Long beforeSequence,
                                                  @RequestParam(value = "limit", defaultValue = "50") int limit,
                                                  ServerWebExchange exchange) {
        if (limit < 1 || limit > 200) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "limit must be between 1 and 200");
        }
        CurrentUser currentUser = currentUser(exchange);
        ChatSessionState state = persistenceRepository.findSession(sessionId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "session not found"));
        assertSessionOwner(state, currentUser);
        return ApiResponse.success(persistenceRepository.messagePage(sessionId, beforeSequence, limit));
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
        ChatSessionState state = session(request.sessionId(), "Stream Chat", currentUser);
        String clientMessageId = request.clientMessageId() == null || request.clientMessageId().isBlank()
                ? (clientProvidedStreamId ? streamId : null) : request.clientMessageId();
        Optional<ChatMessage> replayUser = persistenceRepository.findMessageByClientId(state.id(), clientMessageId);
        if (replayUser.isPresent()) {
            Optional<ChatMessage> replayReply = persistenceRepository.findReplyToMessage(replayUser.get().id());
            if (replayReply.isPresent()) {
                if ("GENERATING".equals(replayReply.get().status())) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "message is still generating");
                }
                return persistedStream(replayReply.get());
            }
        }
        ChatSessionLease lease = sessionLock.tryLease(state.id());
        if (lease.conflict()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "当前会话正在生成中，请稍后再试");
        }
        boolean ownerReserved = false;
        boolean activeRegistered = false;
        String generatingAssistantMessageId = null;
        try {
            reserveStreamOwner(streamId, currentUser);
            ownerReserved = true;
            ChatMessage userMessage = persistenceRepository.appendCompleted(new AppendChatMessageCommand(
                    state.id(), currentUser.userId(), "user", request.content(), estimateTokens(request.content()),
                    clientMessageId, null, Map.of("streamId", streamId), Instant.now()));
            recentMessageCache.append(state.id(), userMessage);
            ChatMessage assistantMessage = persistenceRepository.createGenerating(new AppendChatMessageCommand(
                    state.id(), currentUser.userId(), "assistant", "", 0, null, userMessage.id(),
                    Map.of("streamId", streamId), Instant.now()));
            streamingPersistenceCoordinator.register(assistantMessage);
            generatingAssistantMessageId = assistantMessage.id();
            ActiveChatStream active = new ActiveChatStream(state.id(), currentUser.userId(), userMessage.id(),
                    assistantMessage.id(), new StringBuilder(), new AtomicBoolean(false), new AtomicBoolean(false),
                    new ConcurrentHashMap<>());
            if (!streamRegistry.register(streamId, active)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "stream already exists");
            }
            activeRegistered = true;
            long streamTail = Math.max(state.lastMessageSequence(), assistantMessage.sequenceNo());
            List<ChatMessage> recent = recentMessageCache.getOrLoad(state.id(), streamTail,
                    () -> persistenceRepository.recentMessages(state.id(), 20));
            ChatSession session = snapshot(state, recent);
            QueryRewriteResult rewriteResult = queryRewriteService.rewriteDetailed(request.content(), recent, state.summary());
            String rewrittenQuery = rewriteResult.rewrittenQuery();
            List<LongTermMemoryHit> memories = longTermMemoryService.search(rewrittenQuery, 5, 0.70, currentUser.userId());
            String memoryContext = longTermMemoryService.buildPromptContext(memories, currentUser.userId());
            List<Map<String, Object>> chunks = retrieveKnowledge(request.sessionId(), request.content(), rewrittenQuery, authorization(exchange));
            queryRewriteMetrics.recordRetrieval(rewriteResult, !chunks.isEmpty());
            redisCache.markGenerating(state.id());

            Flux<ChatStreamEvent> events = chunks.isEmpty()
                    ? unknownStream()
                    : modelStreamService.stream(request.model(), buildGroundedPrompt(request.content(), rewrittenQuery, session.summary(), recent, memoryContext, chunks), streamId);

            return events
                    .takeUntilOther(cancelSignal(streamId, active))
                    .onErrorResume(error -> Flux.just(new ChatStreamEvent(nextReplayId(streamId), ChatStreamEventType.ERROR,
                            Map.of("message", error.getMessage() == null ? "stream error" : error.getMessage()))))
                    .doOnNext(event -> {
                        lease.refresh();
                        handleStreamEvent(streamId, active, event);
                    })
                    .doOnCancel(() -> active.cancelled().set(true))
                    .doFinally(signalType -> {
                        try {
                            finishStream(streamId, state, session, active);
                        } finally {
                            recentMessageCache.invalidate(state.id());
                            redisCache.markIdle(state.id());
                            lease.release();
                        }
                    })
                    .map(this::toSse);
        } catch (RuntimeException | Error exception) {
            if (generatingAssistantMessageId != null) {
                try {
                    streamingPersistenceCoordinator.complete(generatingAssistantMessageId, "", "FAILED",
                            Map.of("streamId", streamId, "streamStatus", "failed",
                                    "failureType", exception.getClass().getSimpleName()));
                } catch (RuntimeException persistenceException) {
                    log.warn("chat_stream_setup_failure_persist_failed streamId={} messageId={}",
                            streamId, generatingAssistantMessageId, persistenceException);
                }
            }
            if (activeRegistered) {
                streamRegistry.removeActive(streamId);
            }
            if (ownerReserved) {
                replayBuffer.releaseOwner(streamId, currentUser.userId());
            }
            recentMessageCache.invalidate(state.id());
            redisCache.markIdle(state.id());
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

    private ChatSessionState session(String sessionId, String fallbackTitle, CurrentUser currentUser) {
        String id = sessionId == null || sessionId.isBlank() ? UUID.randomUUID().toString() : sessionId;
        ChatSessionState state = persistenceRepository.findSession(id)
                .orElseGet(() -> persistenceRepository.ensureSession(id, fallbackTitle, currentUser.userId()));
        assertSessionOwner(state, currentUser);
        return state;
    }

    private ChatSession snapshot(ChatSessionState state, List<ChatMessage> messages) {
        return new ChatSession(state.id(), state.title(), state.summary(), state.createTime(), state.updateTime(),
                new ArrayList<>(messages), state.userId());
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

    private Flux<ServerSentEvent<Map<String, Object>>> persistedStream(ChatMessage message) {
        return Flux.just(
                        new ChatStreamEvent(1, ChatStreamEventType.META,
                                Map.of("provider", "mysql-replay", "status", message.status())),
                        new ChatStreamEvent(2, ChatStreamEventType.TOKEN, Map.of("content", message.content())),
                        new ChatStreamEvent(3, ChatStreamEventType.DONE, Map.of()))
                .map(this::toSse);
    }

    private void handleStreamEvent(String streamId, ActiveChatStream active, ChatStreamEvent event) {
        replayBuffer.append(streamId, event);
        if (event.type() == ChatStreamEventType.TOKEN) {
            Object content = event.data().get("content");
            if (content instanceof String text) {
                active.answer().append(text);
                streamingPersistenceCoordinator.onSnapshot(active.assistantMessageId(), active.answer().toString());
            }
        }
        if (event.type() == ChatStreamEventType.METRICS) {
            active.metrics().putAll(event.data());
        }
        if (event.type() == ChatStreamEventType.ERROR) {
            active.metrics().put("streamFailed", true);
        }
    }

    private void finishStream(String streamId, ChatSessionState state, ChatSession session, ActiveChatStream active) {
        if (!active.saved().compareAndSet(false, true)) {
            streamRegistry.removeActive(streamId);
            return;
        }
        try {
            String answer = active.answer().toString();
            String status = active.cancelled().get() ? "CANCELLED"
                    : Boolean.TRUE.equals(active.metrics().get("streamFailed")) ? "FAILED" : "COMPLETED";
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("streamId", streamId);
            metadata.put("streamStatus", status.toLowerCase(Locale.ROOT));
            metadata.putAll(active.metrics());
            streamingPersistenceCoordinator.complete(active.assistantMessageId(), answer, status, metadata);
            long assistantSequence = session.messages().stream()
                    .filter(message -> active.assistantMessageId().equals(message.id()))
                    .mapToLong(ChatMessage::sequenceNo).findFirst().orElse(state.lastMessageSequence() + 2);
            ChatMessage assistantMessage = new ChatMessage(active.assistantMessageId(), "assistant", answer,
                    estimateTokens(answer), false, metadata, Instant.now(), assistantSequence,
                    status, null, active.userMessageId(), 1, Instant.now());
            recentMessageCache.invalidate(state.id());
            session.messages().removeIf(message -> active.assistantMessageId().equals(message.id()));
            session.messages().add(assistantMessage);
            ChatSession updated = snapshot(state, session.messages());
            longTermMemoryService.captureAfterChat(updated, active.userMessageId(), lastUserContent(session), answer, active.userId());
            redisCache.saveSession(updated);
            summaryTaskPublisher.requestIfEligible(state.id());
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

    private void assertSessionOwner(ChatSessionState session, CurrentUser currentUser) {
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
