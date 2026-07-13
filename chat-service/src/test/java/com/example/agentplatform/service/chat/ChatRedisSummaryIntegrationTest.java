package com.example.agentplatform.service.chat;

import com.example.agentplatform.dao.chat.ChatPersistenceRepository;
import com.example.agentplatform.common.redis.AgentRedisKeys;
import com.example.agentplatform.common.redis.AgentRedisProperties;
import com.example.agentplatform.domain.chat.AppendChatMessageCommand;
import com.example.agentplatform.domain.chat.ChatSessionState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "auth.jwt.secret=integration-only-placeholder-value-32",
        "agent.chat.persistence.summary-enabled=false",
        "agent.chat.persistence.archive-enabled=false",
        "agent.memory.enabled=false"
})
@EnabledIfEnvironmentVariable(named = "CHAT_REDIS_IT", matches = "true")
class ChatRedisSummaryIntegrationTest {
    @Autowired
    private ChatPersistenceRepository repository;

    @Autowired
    private ChatSummaryProcessor processor;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private AgentRedisProperties redisProperties;

    private String summaryStream;

    @BeforeEach
    void clearSummaryStream() {
        summaryStream = new AgentRedisKeys(redisProperties.getEnv()).chatSummaryTasks();
        redisTemplate.delete(summaryStream);
    }

    @Test
    void redisStreamWorkerSummarizesTwentyEligibleMessagesAndAdvancesMysqlWatermarkBeforeAck() throws Exception {
        String sessionId = createEligibleSession("summary-happy");
        WorkerHarness harness = workerHarness(50);

        harness.publisher().requestIfEligible(sessionId);
        harness.worker().poll();

        ChatSessionState state = awaitSummaryWatermark(sessionId, 20);
        assertEquals(20L, state.summaryUpToSequence());
        assertFalse(state.summary().isBlank());
    }

    @Test
    void stalePendingTaskIsClaimedByAnotherConsumerAndAcknowledgedAfterMysqlCas() throws Exception {
        String sessionId = createEligibleSession("summary-pending");
        WorkerHarness harness = workerHarness(50);
        harness.worker().poll();
        harness.publisher().requestIfEligible(sessionId);

        List<MapRecord<String, Object, Object>> abandoned = redisTemplate.opsForStream().read(
                Consumer.from("chat-summary-workers", "abandoned-consumer"),
                StreamReadOptions.empty().count(1),
                StreamOffset.create(summaryStream, ReadOffset.lastConsumed()));
        assertNotNull(abandoned);
        assertEquals(1, abandoned.size());
        Thread.sleep(100);

        harness.worker().poll();

        assertEquals(20L, awaitSummaryWatermark(sessionId, 20).summaryUpToSequence());
        assertEquals(0, redisTemplate.opsForStream()
                .pending(summaryStream, "chat-summary-workers", Range.unbounded(), 20).size());
    }

    @Test
    void mysqlPendingWatermarkRepublishesTaskAfterRedisStreamLoss() throws Exception {
        String sessionId = createEligibleSession("summary-republish");
        WorkerHarness harness = workerHarness(50);
        harness.publisher().requestIfEligible(sessionId);
        assertEquals(20L, repository.findSession(sessionId).orElseThrow().summaryRequestedUpToSequence());

        redisTemplate.delete(summaryStream);
        harness.publisher().republishPending();
        harness.worker().poll();

        assertEquals(20L, awaitSummaryWatermark(sessionId, 20).summaryUpToSequence());
        assertFalse(repository.findSession(sessionId).orElseThrow().summary().isBlank());
    }

    private String createEligibleSession(String prefix) {
        String suffix = UUID.randomUUID().toString();
        String sessionId = prefix + "-" + suffix;
        String userId = "summary-user-" + suffix;
        repository.ensureSession(sessionId, "summary", userId);
        for (int index = 1; index <= 40; index++) {
            repository.appendCompleted(new AppendChatMessageCommand(
                    sessionId, userId, index % 2 == 0 ? "assistant" : "user", "message-" + index,
                    2, null, null, Map.of(), Instant.now()));
        }
        return sessionId;
    }

    @SuppressWarnings("unchecked")
    private WorkerHarness workerHarness(long pendingIdleMs) {
        ObjectProvider<StringRedisTemplate> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(redisTemplate);
        ChatPersistenceProperties properties = new ChatPersistenceProperties();
        properties.setSummaryEnabled(true);
        properties.setSummaryPendingIdleMs(pendingIdleMs);
        return new WorkerHarness(
                new ChatSummaryTaskPublisher(repository, provider, properties, redisProperties),
                new ChatSummaryWorker(provider, processor, properties, redisProperties));
    }

    private ChatSessionState awaitSummaryWatermark(String sessionId, long expected) throws InterruptedException {
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(5).toNanos();
        ChatSessionState state = repository.findSession(sessionId).orElseThrow();
        while (state.summaryUpToSequence() < expected && System.nanoTime() < deadline) {
            Thread.sleep(25);
            state = repository.findSession(sessionId).orElseThrow();
        }
        return state;
    }

    private record WorkerHarness(ChatSummaryTaskPublisher publisher, ChatSummaryWorker worker) {
    }
}
