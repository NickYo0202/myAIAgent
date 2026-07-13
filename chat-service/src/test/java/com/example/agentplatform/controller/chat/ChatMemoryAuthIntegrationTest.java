package com.example.agentplatform.controller.chat;

import com.example.agentplatform.common.auth.JwtAuthProperties;
import com.example.agentplatform.common.auth.JwtTokenParser;
import com.example.agentplatform.domain.chat.ChatSession;
import com.example.agentplatform.domain.chat.ChatMessage;
import com.example.agentplatform.domain.chat.ChatMessagePage;
import com.example.agentplatform.domain.chat.ChatSessionState;
import com.example.agentplatform.domain.chat.AppendChatMessageCommand;
import com.example.agentplatform.domain.chat.MemoryMetrics;
import com.example.agentplatform.service.chat.ActiveChatStream;
import com.example.agentplatform.service.chat.ChatStreamRegistry;
import com.example.agentplatform.service.chat.ChatStreamReplayBuffer;
import com.example.agentplatform.service.chat.LongTermMemoryService;
import com.example.agentplatform.service.chat.ModelStreamService;
import com.example.agentplatform.service.chat.QueryRewriteMetrics;
import com.example.agentplatform.service.chat.QueryRewriteService;
import com.example.agentplatform.service.chat.QueryRewriteResult;
import com.example.agentplatform.service.chat.StreamingPersistenceCoordinator;
import com.example.agentplatform.service.chat.ChatSummaryTaskPublisher;
import com.example.agentplatform.util.chat.redis.ChatLockAttempt;
import com.example.agentplatform.util.chat.redis.ChatSessionLease;
import com.example.agentplatform.util.chat.redis.ChatRedisCache;
import com.example.agentplatform.util.chat.redis.ChatSessionLock;
import com.example.agentplatform.dao.chat.ChatPersistenceRepository;
import com.example.agentplatform.util.chat.redis.RecentMessageCache;
import com.example.agentplatform.config.chat.ChatApiExceptionHandler;
import com.example.agentplatform.config.chat.ChatAuthWebFilter;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ChatMemoryAuthIntegrationTest {
    private static final String JWT_SECRET = "chat-test-secret-1234567890-chat-test-secret";
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void createSessionUsesIncrementalMysqlRepository() throws Exception {
        Fixtures fixtures = fixtures();
        WebTestClient client = client(fixtures);

        createSession(client, userToken("user-a"), "enterprise chat");

        verify(fixtures.persistenceRepository()).ensureSession(anyString(), eq("enterprise chat"), eq("user-a"));
    }

    @Test
    void missingTokenReturns401ForChatAndMemoryApis() {
        Fixtures fixtures = fixtures();
        WebTestClient client = client(fixtures);

        client.post()
                .uri("/api/chat/session")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("title", "missing token"))
                .exchange()
                .expectStatus().isUnauthorized()
                .expectBody()
                .jsonPath("$.code").isEqualTo(-1);

        client.get()
                .uri("/api/memory/list")
                .exchange()
                .expectStatus().isUnauthorized()
                .expectBody()
                .jsonPath("$.code").isEqualTo(-1);
    }

    @Test
    void userCannotAccessAnotherUsersChatSession() throws Exception {
        Fixtures fixtures = fixtures();
        WebTestClient client = client(fixtures);

        String sessionId = createSession(client, userToken("user-a"), "owned by A");

        client.get()
                .uri("/api/chat/session/{sessionId}/state", sessionId)
                .header("Authorization", "Bearer " + userToken("user-b"))
                .exchange()
                .expectStatus().isForbidden()
                .expectBody()
                .jsonPath("$.code").isEqualTo(-1);

        client.post()
                .uri("/api/chat/send")
                .header("Authorization", "Bearer " + userToken("user-b"))
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("sessionId", sessionId, "content", "hello"))
                .exchange()
                .expectStatus().isForbidden()
                .expectBody()
                .jsonPath("$.code").isEqualTo(-1);
    }

    @Test
    void sendReturnsConflictWhenSessionIsAlreadyGenerating() throws Exception {
        Fixtures fixtures = fixtures();
        when(fixtures.sessionLock().tryLease(anyString())).thenReturn(ChatSessionLease.conflicted());
        WebTestClient client = client(fixtures);

        String sessionId = createSession(client, userToken("user-a"), "busy");

        client.post()
                .uri("/api/chat/send")
                .header("Authorization", "Bearer " + userToken("user-a"))
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("sessionId", sessionId, "content", "hello"))
                .exchange()
                .expectStatus().isEqualTo(409)
                .expectBody()
                .jsonPath("$.code").isEqualTo(-1);

        verify(fixtures.queryRewriteService(), never()).rewriteDetailed(anyString(), anyList(), anyString());
    }

    @Test
    void ordinarySendPersistsUserAndAssistantIncrementally() throws Exception {
        Fixtures fixtures = fixtures();
        WebTestClient client = client(fixtures);
        String sessionId = createSession(client, userToken("user-a"), "ordinary");

        client.post()
                .uri("/api/chat/send")
                .header("Authorization", "Bearer " + userToken("user-a"))
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("sessionId", sessionId, "content", "hello", "clientMessageId", "ordinary-1"))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.code").isEqualTo(0)
                .jsonPath("$.data.role").isEqualTo("assistant");

        verify(fixtures.persistenceRepository(), org.mockito.Mockito.times(2))
                .appendCompleted(any(AppendChatMessageCommand.class));
    }

    @Test
    void duplicateClientMessageReturnsConflictWhileOriginalReplyIsGenerating() throws Exception {
        Fixtures fixtures = fixtures();
        WebTestClient client = client(fixtures);
        String sessionId = createSession(client, userToken("user-a"), "idempotent");
        Instant now = Instant.now();
        ChatMessage generating = new ChatMessage("assistant-existing", "assistant", "partial", 1, false,
                Map.of(), now, 2, "GENERATING", null, "message-1", 1, now);
        when(fixtures.persistenceRepository().findReplyToMessage(anyString())).thenReturn(Optional.of(generating));

        client.post()
                .uri("/api/chat/send")
                .header("Authorization", "Bearer " + userToken("user-a"))
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("sessionId", sessionId, "content", "hello", "clientMessageId", "client-1"))
                .exchange()
                .expectStatus().isEqualTo(409)
                .expectBody()
                .jsonPath("$.code").isEqualTo(-1);
    }

    @Test
    void duplicateCompletedMessageReturnsStoredReplyEvenWhenSessionIsBusy() throws Exception {
        Fixtures fixtures = fixtures();
        WebTestClient client = client(fixtures);
        String sessionId = createSession(client, userToken("user-a"), "idempotent replay");
        Instant now = Instant.now();
        ChatMessage user = new ChatMessage("user-existing", "user", "hello", 1, false, Map.of(), now,
                1, "COMPLETED", "client-completed", null, 0, now);
        ChatMessage assistant = new ChatMessage("assistant-existing", "assistant", "stored answer", 2, false,
                Map.of(), now, 2, "COMPLETED", null, user.id(), 0, now);
        when(fixtures.persistenceRepository().findMessageByClientId(sessionId, "client-completed"))
                .thenReturn(Optional.of(user));
        when(fixtures.persistenceRepository().findReplyToMessage(user.id())).thenReturn(Optional.of(assistant));
        when(fixtures.sessionLock().tryLease(sessionId)).thenReturn(ChatSessionLease.conflicted());

        client.post()
                .uri("/api/chat/send")
                .header("Authorization", "Bearer " + userToken("user-a"))
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("sessionId", sessionId, "content", "hello", "clientMessageId", "client-completed"))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.data.id").isEqualTo("assistant-existing")
                .jsonPath("$.data.content").isEqualTo("stored answer");

        verify(fixtures.sessionLock(), never()).tryLease(sessionId);
    }

    @Test
    void sessionStateDoesNotReadRedisWhenSessionIsUnknown() {
        Fixtures fixtures = fixtures();
        WebTestClient client = client(fixtures);

        client.get()
                .uri("/api/chat/session/{sessionId}/state", "missing-session")
                .header("Authorization", "Bearer " + userToken("user-a"))
                .exchange()
                .expectStatus().isNotFound()
                .expectBody()
                .jsonPath("$.code").isEqualTo(-1);

        verify(fixtures.redisCache(), never()).state(anyString());
    }

    @Test
    void messageHistoryUsesCursorAndEnforcesSessionOwnership() throws Exception {
        Fixtures fixtures = fixtures();
        WebTestClient client = client(fixtures);
        String sessionId = createSession(client, userToken("user-a"), "history");

        client.get()
                .uri("/api/chat/session/{sessionId}/messages?beforeSequence=100&limit=50", sessionId)
                .header("Authorization", "Bearer " + userToken("user-a"))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.data.items").isArray();
        verify(fixtures.persistenceRepository()).messagePage(sessionId, 100L, 50);

        client.get()
                .uri("/api/chat/session/{sessionId}/messages", sessionId)
                .header("Authorization", "Bearer " + userToken("user-b"))
                .exchange()
                .expectStatus().isForbidden();
    }

    @Test
    void userCannotCancelAnotherUsersActiveStream() {
        Fixtures fixtures = fixtures();
        fixtures.streamRegistry().register("stream-a", new ActiveChatStream(
                "session-a",
                "user-a",
                "message-a",
                new StringBuilder(),
                new AtomicBoolean(false),
                new AtomicBoolean(false),
                new ConcurrentHashMap<>()
        ));
        WebTestClient client = client(fixtures);

        client.post()
                .uri("/api/chat/stream/{streamId}/cancel", "stream-a")
                .header("Authorization", "Bearer " + userToken("user-b"))
                .exchange()
                .expectStatus().isForbidden()
                .expectBody()
                .jsonPath("$.code").isEqualTo(-1);
    }

    @Test
    void userCannotCancelStreamWhenOwnerIsUnknown() {
        Fixtures fixtures = fixtures();
        WebTestClient client = client(fixtures);

        client.post()
                .uri("/api/chat/stream/{streamId}/cancel", "missing-stream")
                .header("Authorization", "Bearer " + userToken("user-a"))
                .exchange()
                .expectStatus().isNotFound()
                .expectBody()
                .jsonPath("$.code").isEqualTo(-1);

        verify(fixtures.replayBuffer(), never()).cancel(anyString());
        verify(fixtures.modelStreamService(), never()).cancel(anyString());
    }

    @Test
    void streamOwnerCanCancelActiveGeneration() {
        Fixtures fixtures = fixtures();
        ActiveChatStream active = new ActiveChatStream(
                "session-a", "user-a", "message-a", new StringBuilder(), new AtomicBoolean(false),
                new AtomicBoolean(false), new ConcurrentHashMap<>());
        fixtures.streamRegistry().register("stream-a", active);
        WebTestClient client = client(fixtures);

        client.post()
                .uri("/api/chat/stream/{streamId}/cancel", "stream-a")
                .header("Authorization", "Bearer " + userToken("user-a"))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.data.status").isEqualTo("cancelled");

        assertEquals(true, active.cancelled().get());
        verify(fixtures.replayBuffer()).cancel("stream-a");
        verify(fixtures.modelStreamService()).cancel("stream-a");
    }

    @Test
    void streamReplayRequiresKnownOwnerBeforeReadingReplayBuffer() {
        Fixtures fixtures = fixtures();
        WebTestClient client = client(fixtures);

        client.post()
                .uri("/api/chat/stream")
                .header("Authorization", "Bearer " + userToken("user-a"))
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("streamId", "missing-stream", "lastEventId", 0, "sessionId", "session-a", "content", "hello"))
                .exchange()
                .expectStatus().isNotFound()
                .expectBody()
                .jsonPath("$.code").isEqualTo(-1);

        verify(fixtures.replayBuffer(), never()).replayOrError(anyString(), anyLong());
    }

    @Test
    void streamReplayRejectsDifferentReplayOwner() {
        Fixtures fixtures = fixtures();
        when(fixtures.replayBuffer().owner("stream-a")).thenReturn(Optional.of("user-a"));
        WebTestClient client = client(fixtures);

        client.post()
                .uri("/api/chat/stream")
                .header("Authorization", "Bearer " + userToken("user-b"))
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("streamId", "stream-a", "lastEventId", 0, "sessionId", "session-b", "content", "hello"))
                .exchange()
                .expectStatus().isForbidden()
                .expectBody()
                .jsonPath("$.code").isEqualTo(-1);

        verify(fixtures.replayBuffer(), never()).replayOrError(anyString(), anyLong());
    }

    @Test
    void userCannotStartNewStreamUsingAnotherUsersActiveStreamId() {
        Fixtures fixtures = fixtures();
        fixtures.streamRegistry().register("stream-a", new ActiveChatStream(
                "session-a",
                "user-a",
                "message-a",
                new StringBuilder(),
                new AtomicBoolean(false),
                new AtomicBoolean(false),
                new ConcurrentHashMap<>()
        ));
        WebTestClient client = client(fixtures);

        client.post()
                .uri("/api/chat/stream")
                .header("Authorization", "Bearer " + userToken("user-b"))
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("streamId", "stream-a", "sessionId", "session-b", "content", "hello"))
                .exchange()
                .expectStatus().isForbidden()
                .expectBody()
                .jsonPath("$.code").isEqualTo(-1);

        verify(fixtures.replayBuffer(), never()).reserveOwner(eq("stream-a"), eq("user-b"));
    }

    @Test
    void userCannotStartNewStreamUsingAnotherUsersReplayStreamId() {
        Fixtures fixtures = fixtures();
        when(fixtures.replayBuffer().owner("stream-a")).thenReturn(Optional.of("user-a"));
        WebTestClient client = client(fixtures);

        client.post()
                .uri("/api/chat/stream")
                .header("Authorization", "Bearer " + userToken("user-b"))
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("streamId", "stream-a", "sessionId", "session-b", "content", "hello"))
                .exchange()
                .expectStatus().isForbidden()
                .expectBody()
                .jsonPath("$.code").isEqualTo(-1);

        verify(fixtures.replayBuffer(), never()).reserveOwner(eq("stream-a"), eq("user-b"));
    }

    @Test
    void userCannotStartNewStreamUsingExistingOwnStreamId() {
        Fixtures fixtures = fixtures();
        fixtures.streamRegistry().register("stream-a", new ActiveChatStream(
                "session-a",
                "user-a",
                "message-a",
                new StringBuilder(),
                new AtomicBoolean(false),
                new AtomicBoolean(false),
                new ConcurrentHashMap<>()
        ));
        WebTestClient client = client(fixtures);

        client.post()
                .uri("/api/chat/stream")
                .header("Authorization", "Bearer " + userToken("user-a"))
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("streamId", "stream-a", "sessionId", "session-a", "content", "hello"))
                .exchange()
                .expectStatus().isEqualTo(409)
                .expectBody()
                .jsonPath("$.code").isEqualTo(-1);

        verify(fixtures.replayBuffer(), never()).reserveOwner(eq("stream-a"), eq("user-a"));
    }

    @Test
    void streamReturnsConflictWhenSessionIsAlreadyGenerating() {
        Fixtures fixtures = fixtures();
        when(fixtures.sessionLock().tryLease(anyString())).thenReturn(ChatSessionLease.conflicted());
        WebTestClient client = client(fixtures);

        client.post()
                .uri("/api/chat/stream")
                .header("Authorization", "Bearer " + userToken("user-a"))
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("sessionId", "session-a", "content", "hello"))
                .exchange()
                .expectStatus().isEqualTo(409)
                .expectBody()
                .jsonPath("$.code").isEqualTo(-1);

        verify(fixtures.replayBuffer(), never()).reserveOwner(anyString(), anyString());
    }

    @Test
    void streamCreatesGeneratingAssistantAndFinishesItIncrementally() {
        Fixtures fixtures = fixtures();
        WebTestClient client = client(fixtures);

        client.post()
                .uri("/api/chat/stream")
                .header("Authorization", "Bearer " + userToken("user-a"))
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("streamId", "stream-new", "sessionId", "session-new", "content", "hello"))
                .exchange()
                .expectStatus().isOk()
                .returnResult(Map.class)
                .getResponseBody()
                .collectList()
                .block();

        verify(fixtures.persistenceRepository()).createGenerating(any(AppendChatMessageCommand.class));
        verify(fixtures.streamingPersistenceCoordinator()).register(any(ChatMessage.class));
        verify(fixtures.streamingPersistenceCoordinator()).complete(anyString(), anyString(), eq("COMPLETED"), anyMap());
        verify(fixtures.redisCache()).markIdle("session-new");
    }

    @Test
    void duplicateCompletedStreamIsSynthesizedFromMysqlWithoutGeneratingAgain() throws Exception {
        Fixtures fixtures = fixtures();
        WebTestClient client = client(fixtures);
        String sessionId = createSession(client, userToken("user-a"), "stream replay");
        Instant now = Instant.now();
        ChatMessage user = new ChatMessage("user-existing", "user", "hello", 1, false, Map.of(), now,
                1, "COMPLETED", "stream-replay", null, 0, now);
        ChatMessage assistant = new ChatMessage("assistant-existing", "assistant", "persisted answer", 2, false,
                Map.of(), now, 2, "COMPLETED", null, user.id(), 3, now);
        when(fixtures.persistenceRepository().findMessageByClientId(sessionId, "stream-replay"))
                .thenReturn(Optional.of(user));
        when(fixtures.persistenceRepository().findReplyToMessage(user.id())).thenReturn(Optional.of(assistant));

        client.post()
                .uri("/api/chat/stream")
                .header("Authorization", "Bearer " + userToken("user-a"))
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("streamId", "stream-replay", "sessionId", sessionId, "content", "hello"))
                .exchange()
                .expectStatus().isOk()
                .returnResult(Map.class)
                .getResponseBody().collectList().block();

        verify(fixtures.persistenceRepository(), never()).createGenerating(any(AppendChatMessageCommand.class));
        verify(fixtures.replayBuffer(), never()).reserveOwner(eq("stream-replay"), eq("user-a"));
    }

    @Test
    void memoryApisIgnoreForgedUserIdAndUseJwtUser() {
        Fixtures fixtures = fixtures();
        WebTestClient client = client(fixtures);

        when(fixtures.longTermMemoryService().listActive("user-a")).thenReturn(List.of());
        client.get()
                .uri("/api/memory/list?userId=user-b")
                .header("Authorization", "Bearer " + userToken("user-a"))
                .exchange()
                .expectStatus().isOk();
        verify(fixtures.longTermMemoryService()).listActive("user-a");
        verify(fixtures.longTermMemoryService(), never()).listActive("user-b");

        when(fixtures.longTermMemoryService().saveManual(any())).thenReturn(null);
        client.post()
                .uri("/api/memory/save")
                .header("Authorization", "Bearer " + userToken("user-a"))
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("content", "记住我的偏好", "memoryType", "preference", "userId", "user-b"))
                .exchange()
                .expectStatus().isOk();
        verify(fixtures.longTermMemoryService()).saveManual(any(LongTermMemorySaveRequest.class));
        verify(fixtures.longTermMemoryService()).saveManual(org.mockito.ArgumentMatchers.argThat(request -> "user-a".equals(request.userId())));
    }

    @Test
    void deletingMemoryUsesJwtUserInsteadOfForgedQueryUser() {
        Fixtures fixtures = fixtures();
        WebTestClient client = client(fixtures);
        when(fixtures.longTermMemoryService().delete(99L, "user-a")).thenReturn(false);
        when(fixtures.longTermMemoryService().delete(99L, "user-b")).thenReturn(true);

        client.delete()
                .uri("/api/memory/{memoryId}?userId=user-b", 99L)
                .header("Authorization", "Bearer " + userToken("user-a"))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.data.deleted").isEqualTo(false);

        verify(fixtures.longTermMemoryService()).delete(99L, "user-a");
        verify(fixtures.longTermMemoryService(), never()).delete(99L, "user-b");
    }

    @Test
    void adminMemoryApisRequireAdminRoleAndUsePathUserId() {
        Fixtures fixtures = fixtures();
        WebTestClient client = client(fixtures);
        when(fixtures.longTermMemoryService().metrics("user-b")).thenReturn(new MemoryMetrics(0, Map.of(), Map.of(), 0, 0, 0, 0, 0, 0));

        client.get()
                .uri("/api/admin/memory/users/{userId}/metrics", "user-b")
                .header("Authorization", "Bearer " + userToken("user-a"))
                .exchange()
                .expectStatus().isForbidden()
                .expectBody()
                .jsonPath("$.code").isEqualTo(-1);
        verify(fixtures.longTermMemoryService(), never()).metrics("user-b");

        client.get()
                .uri("/api/admin/memory/users/{userId}/metrics", "user-b")
                .header("Authorization", "Bearer " + adminToken())
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.code").isEqualTo(0);
        verify(fixtures.longTermMemoryService()).metrics("user-b");
    }

    private WebTestClient client(Fixtures fixtures) {
        return WebTestClient.bindToController(fixtures.chatController(), fixtures.memoryController(), fixtures.adminMemoryController())
                .webFilter(new ChatAuthWebFilter(jwtTokenParser(), objectMapper))
                .controllerAdvice(new ChatApiExceptionHandler())
                .configureClient()
                .build();
    }

    private Fixtures fixtures() {
        LongTermMemoryService longTermMemoryService = mock(LongTermMemoryService.class);
        ChatPersistenceRepository persistenceRepository = mock(ChatPersistenceRepository.class);
        RecentMessageCache recentMessageCache = mock(RecentMessageCache.class);
        Map<String, ChatSessionState> persistedSessions = new ConcurrentHashMap<>();
        AtomicLong sequence = new AtomicLong();
        when(persistenceRepository.ensureSession(anyString(), anyString(), anyString())).thenAnswer(invocation -> {
            String id = invocation.getArgument(0);
            String title = invocation.getArgument(1);
            String userId = invocation.getArgument(2);
            return persistedSessions.computeIfAbsent(id, ignored -> sessionState(id, title, userId, sequence.get()));
        });
        when(persistenceRepository.findSession(anyString())).thenAnswer(invocation -> Optional.ofNullable(persistedSessions.get(invocation.getArgument(0))));
        when(persistenceRepository.recentMessages(anyString(), anyInt())).thenReturn(List.of());
        when(persistenceRepository.messagePage(anyString(), any(), anyInt()))
                .thenReturn(new ChatMessagePage(List.of(), null, false));
        when(recentMessageCache.getOrLoad(anyString(), anyLong(), any())).thenAnswer(invocation -> {
            java.util.function.Supplier<List<ChatMessage>> loader = invocation.getArgument(2);
            return loader.get();
        });
        when(persistenceRepository.appendCompleted(any(AppendChatMessageCommand.class))).thenAnswer(invocation -> {
            AppendChatMessageCommand command = invocation.getArgument(0);
            long next = sequence.incrementAndGet();
            return new ChatMessage("message-" + next, command.role(), command.content(), command.tokenCount(), false,
                    command.metadata(), command.createTime(), next, "COMPLETED", command.clientMessageId(),
                    command.replyToMessageId(), 0, command.createTime());
        });
        when(persistenceRepository.createGenerating(any(AppendChatMessageCommand.class))).thenAnswer(invocation -> {
            AppendChatMessageCommand command = invocation.getArgument(0);
            long next = sequence.incrementAndGet();
            return new ChatMessage("message-" + next, "assistant", "", 0, false, command.metadata(),
                    command.createTime(), next, "GENERATING", null, command.replyToMessageId(), 0, command.createTime());
        });
        StreamingPersistenceCoordinator streamingPersistenceCoordinator = mock(StreamingPersistenceCoordinator.class);
        ChatSummaryTaskPublisher summaryTaskPublisher = mock(ChatSummaryTaskPublisher.class);

        ChatRedisCache redisCache = mock(ChatRedisCache.class);
        when(redisCache.state(anyString())).thenReturn(Optional.of(Map.of("status", "IDLE")));
        ChatSessionLock sessionLock = mock(ChatSessionLock.class);
        when(sessionLock.tryLock(anyString())).thenReturn(new ChatLockAttempt(Optional.empty(), false));
        when(sessionLock.tryLease(anyString())).thenReturn(ChatSessionLease.unlocked());

        QueryRewriteService queryRewriteService = mock(QueryRewriteService.class);
        when(queryRewriteService.rewriteDetailed(anyString(), anyList(), anyString())).thenAnswer(invocation -> {
            String query = invocation.getArgument(0);
            return new QueryRewriteResult(query, query, false, "NONE", 1.0, "standalone", 0);
        });
        QueryRewriteMetrics queryRewriteMetrics = mock(QueryRewriteMetrics.class);
        ModelStreamService modelStreamService = mock(ModelStreamService.class);
        when(modelStreamService.stream(anyString(), anyString(), anyString())).thenReturn(Flux.empty());
        ChatStreamReplayBuffer replayBuffer = mock(ChatStreamReplayBuffer.class);
        when(replayBuffer.reserveOwner(anyString(), anyString())).thenReturn(true);
        ChatStreamRegistry streamRegistry = new ChatStreamRegistry();

        ChatController chatController = new ChatController(
                longTermMemoryService,
                persistenceRepository,
                recentMessageCache,
                redisCache,
                sessionLock,
                queryRewriteService,
                queryRewriteMetrics,
                modelStreamService,
                replayBuffer,
                streamRegistry,
                streamingPersistenceCoordinator,
                summaryTaskPublisher
        );
        MemoryController memoryController = new MemoryController(longTermMemoryService, persistenceRepository,
                recentMessageCache, summaryTaskPublisher);
        AdminMemoryController adminMemoryController = new AdminMemoryController(longTermMemoryService);
        return new Fixtures(chatController, memoryController, adminMemoryController, longTermMemoryService, streamRegistry, replayBuffer,
                redisCache, modelStreamService, sessionLock, queryRewriteService, persistenceRepository,
                streamingPersistenceCoordinator);
    }

    private ChatSessionState sessionState(String id, String title, String userId, long lastSequence) {
        Instant now = Instant.parse("2026-07-13T00:00:00Z");
        return new ChatSessionState(id, userId, title, "", 0, lastSequence + 1, lastSequence,
                0, 0, 0, lastSequence, lastSequence, 0, now, now, now);
    }

    private String createSession(WebTestClient client, String token, String title) throws Exception {
        EntityExchangeResult<byte[]> result = client.post()
                .uri("/api/chat/session")
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("title", title))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .returnResult();
        Map<String, Object> body = objectMapper.readValue(result.getResponseBody(), new TypeReference<>() {});
        Map<?, ?> data = (Map<?, ?>) body.get("data");
        return String.valueOf(data.get("id"));
    }

    private JwtTokenParser jwtTokenParser() {
        JwtAuthProperties properties = new JwtAuthProperties();
        properties.setSecret(JWT_SECRET);
        return new JwtTokenParser(objectMapper, properties);
    }

    private String userToken(String userId) {
        return token(userId, userId, "USER");
    }

    private String adminToken() {
        return token("admin-1", "admin", "ADMIN");
    }

    private String token(String userId, String username, String role) {
        try {
            String header = objectMapper.writeValueAsString(Map.of("alg", "HS256", "typ", "JWT"));
            String payload = objectMapper.writeValueAsString(Map.of(
                    "sub", userId,
                    "username", username,
                    "role", role,
                    "jti", "jti-" + userId,
                    "iat", Instant.now().getEpochSecond(),
                    "exp", Instant.now().plusSeconds(600).getEpochSecond()
            ));
            String unsigned = base64Url(header) + "." + base64Url(payload);
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(JWT_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return unsigned + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(unsigned.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private String base64Url(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private record Fixtures(ChatController chatController,
                            MemoryController memoryController,
                            AdminMemoryController adminMemoryController,
                            LongTermMemoryService longTermMemoryService,
                            ChatStreamRegistry streamRegistry,
                            ChatStreamReplayBuffer replayBuffer,
                            ChatRedisCache redisCache,
                            ModelStreamService modelStreamService,
                            ChatSessionLock sessionLock,
                            QueryRewriteService queryRewriteService,
                            ChatPersistenceRepository persistenceRepository,
                            StreamingPersistenceCoordinator streamingPersistenceCoordinator) {
    }
}
