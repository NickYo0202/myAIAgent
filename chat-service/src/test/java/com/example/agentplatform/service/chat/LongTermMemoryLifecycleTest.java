package com.example.agentplatform.dao.chat;

import com.example.agentplatform.controller.chat.LongTermMemorySaveRequest;
import com.example.agentplatform.domain.chat.LongTermMemoryHit;
import com.example.agentplatform.domain.chat.LongTermMemoryRecord;
import com.example.agentplatform.domain.chat.LongTermMemoryView;
import com.example.agentplatform.domain.chat.MemoryLogEntry;
import com.example.agentplatform.domain.chat.MemoryMetrics;
import com.example.agentplatform.domain.chat.MemoryVector;
import com.example.agentplatform.domain.chat.MemoryVectorHit;
import com.example.agentplatform.service.chat.LongTermMemoryProperties;
import com.example.agentplatform.service.chat.LongTermMemoryService;
import com.example.agentplatform.util.chat.embedding.MemoryEmbeddingModel;
import com.example.agentplatform.util.chat.redis.MemoryRedisCache;
import com.example.agentplatform.util.chat.vector.LocalMemoryVectorStore;
import com.example.agentplatform.util.chat.vector.MemoryVectorStore;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class LongTermMemoryLifecycleTest {
    private static final String TEST_USER_ID = "user-1";

    @Test
    void duplicateMemoryTouchesExistingAndSkipsInsert() {
        MemoryHarness harness = new MemoryHarness();
        LongTermMemoryView first = harness.service.saveManual(request("preference", "我喜欢简洁回答", 0.80));
        harness.vectorStore.nextSearchScores = Map.of(first.memoryId(), 0.98);

        LongTermMemoryView second = harness.service.saveManual(request("preference", "我喜欢简洁回答", 0.80));

        assertEquals(first.memoryId(), second.memoryId());
        assertEquals(1, harness.mapper.insertCount);
        assertEquals(1, harness.mapper.accessCount(first.memoryId()));
        assertTrue(harness.mapper.actions(first.memoryId()).contains("DUPLICATE_SKIP"));
    }

    @Test
    void moreSpecificMemoryReplacesOldVersion() {
        MemoryHarness harness = new MemoryHarness();
        LongTermMemoryView old = harness.service.saveManual(request("preference", "我喜欢喝咖啡", 0.60));
        harness.vectorStore.nextSearchScores = Map.of(old.memoryId(), 0.86);

        LongTermMemoryView newer = harness.service.saveManual(request("preference", "我喜欢喝浅烘焙手冲咖啡，不加糖", 0.90));

        assertNotEquals(old.memoryId(), newer.memoryId());
        assertEquals("DECAY", harness.mapper.status(old.memoryId()));
        assertEquals(newer.memoryId(), harness.mapper.replacedBy(old.memoryId()));
        assertEquals(2, harness.mapper.version(newer.memoryId()));
        assertTrue(harness.mapper.actions(old.memoryId()).contains("MERGE_REPLACED"));
        assertTrue(harness.mapper.actions(newer.memoryId()).contains("MERGE_NEW_VERSION"));
    }

    @Test
    void conflictingMemoryDecaysOldMemoryAndKeepsNewActive() {
        MemoryHarness harness = new MemoryHarness();
        LongTermMemoryView old = harness.service.saveManual(request("preference", "我喜欢用 DeepSeek 作为主模型", 0.80));
        harness.vectorStore.nextSearchScores = Map.of(old.memoryId(), 0.82);

        LongTermMemoryView newer = harness.service.saveManual(request("preference", "我不喜欢用 DeepSeek 作为主模型", 0.90));

        assertEquals("DECAY", harness.mapper.status(old.memoryId()));
        assertEquals("ACTIVE", harness.mapper.status(newer.memoryId()));
        assertEquals(newer.memoryId(), harness.mapper.replacedBy(old.memoryId()));
        assertTrue(harness.mapper.actions(old.memoryId()).contains("CONFLICT_RESOLVED"));
    }

    @Test
    void highSimilarityConflictIsResolvedBeforeDuplicateSkip() {
        MemoryHarness harness = new MemoryHarness();
        LongTermMemoryView old = harness.service.saveManual(request("preference", "我喜欢用 Qwen 作为主模型", 0.80));
        harness.vectorStore.nextSearchScores = Map.of(old.memoryId(), 0.98);

        LongTermMemoryView newer = harness.service.saveManual(request("preference", "我不喜欢用 Qwen 作为主模型", 0.90));

        assertNotEquals(old.memoryId(), newer.memoryId());
        assertEquals("DECAY", harness.mapper.status(old.memoryId()));
        assertTrue(harness.mapper.actions(old.memoryId()).contains("CONFLICT_RESOLVED"));
        assertFalse(harness.mapper.actions(old.memoryId()).contains("DUPLICATE_SKIP"));
    }

    @Test
    void lowSimilarityConflictDoesNotDecayUnrelatedMemory() {
        MemoryHarness harness = new MemoryHarness();
        LongTermMemoryView old = harness.service.saveManual(request("preference", "我喜欢用 DeepSeek 作为主模型", 0.80));
        harness.vectorStore.nextSearchScores = Map.of(old.memoryId(), 0.50);

        LongTermMemoryView newer = harness.service.saveManual(request("preference", "我不喜欢用 DeepSeek 作为主模型", 0.90));

        assertNotEquals(old.memoryId(), newer.memoryId());
        assertEquals("ACTIVE", harness.mapper.status(old.memoryId()));
        assertEquals("ACTIVE", harness.mapper.status(newer.memoryId()));
        assertFalse(harness.mapper.actions(old.memoryId()).contains("CONFLICT_RESOLVED"));
    }

    @Test
    void expiredMemoryLifecycleMarksExpiredAndSearchDoesNotRecallIt() {
        MemoryHarness harness = new MemoryHarness();
        LongTermMemoryView memory = harness.service.saveManual(request("fact", "临时会议在周五", 0.50));
        harness.mapper.setExpireTime(memory.memoryId(), Instant.now().minus(1, ChronoUnit.DAYS));
        harness.vectorStore.nextSearchScores = Map.of(memory.memoryId(), 0.99);

        Map<String, Integer> result = harness.service.runLifecycle(TEST_USER_ID);
        List<LongTermMemoryHit> hits = harness.service.search("会议", 5, 0.0, TEST_USER_ID);

        assertEquals(1, result.get("expired"));
        assertEquals("EXPIRED", harness.mapper.status(memory.memoryId()));
        assertTrue(hits.isEmpty());
        assertTrue(harness.mapper.actions(memory.memoryId()).contains("EXPIRE"));
    }

    @Test
    void deletedAndExpiredHitsAreFilteredFromPromptContext() {
        MemoryHarness harness = new MemoryHarness();
        LongTermMemoryView active = harness.service.saveManual(request("preference", "回答用中文", 0.80));
        LongTermMemoryView deleted = harness.service.saveManual(request("preference", "回答用英文", 0.80));
        LongTermMemoryView expired = harness.service.saveManual(request("preference", "回答用日文", 0.80));
        harness.mapper.setStatus(deleted.memoryId(), "DELETED");
        harness.mapper.setStatus(expired.memoryId(), "EXPIRED");

        String context = harness.service.buildPromptContext(List.of(
                hit(active.memoryId(), "回答用中文"),
                hit(deleted.memoryId(), "回答用英文"),
                hit(expired.memoryId(), "回答用日文")
        ), TEST_USER_ID);

        assertTrue(context.contains("回答用中文"));
        assertFalse(context.contains("回答用英文"));
        assertFalse(context.contains("回答用日文"));
    }

    @Test
    void highScoreDecayMemoryCanEnterPromptContext() {
        MemoryHarness harness = new MemoryHarness();
        LongTermMemoryView decay = harness.service.saveManual(request("preference", "历史偏好仍然高度相关", 0.90));
        harness.mapper.setStatus(decay.memoryId(), "DECAY");

        String context = harness.service.buildPromptContext(List.of(hit(decay.memoryId(), "历史偏好仍然高度相关", 0.92)), TEST_USER_ID);

        assertTrue(context.contains("历史偏好仍然高度相关"));
    }

    @Test
    void lowScoreDecayMemoryIsNotAddedToPromptContext() {
        MemoryHarness harness = new MemoryHarness();
        LongTermMemoryView decay = harness.service.saveManual(request("preference", "低相关旧偏好", 0.90));
        harness.mapper.setStatus(decay.memoryId(), "DECAY");

        String context = harness.service.buildPromptContext(List.of(hit(decay.memoryId(), "低相关旧偏好", 0.70)), TEST_USER_ID);

        assertFalse(context.contains("低相关旧偏好"));
    }

    @Test
    void localVectorStoreReturnsDecayCandidatesForScoring() {
        LocalMemoryVectorStore store = new LocalMemoryVectorStore();
        MemoryVector query = new MemoryVector(new double[] {1.0, 0.0, 0.0});
        store.upsert(memoryRecord(10, "ACTIVE"), query);
        store.upsert(memoryRecord(11, "DECAY"), query);
        store.upsert(memoryRecord(12, "EXPIRED"), query);
        store.upsert(memoryRecord(13, "DELETED"), query);

        List<Long> ids = store.search(TEST_USER_ID, "global", "default", query, 10).stream()
                .map(MemoryVectorHit::memoryId)
                .toList();

        assertTrue(ids.contains(10L));
        assertTrue(ids.contains(11L));
        assertFalse(ids.contains(12L));
        assertFalse(ids.contains(13L));
    }

    @Test
    void metricsCountStatusesAndLogActions() {
        MemoryHarness harness = new MemoryHarness();
        LongTermMemoryView first = harness.service.saveManual(request("preference", "回答用中文", 0.80));
        LongTermMemoryView second = harness.service.saveManual(request("fact", "项目使用 MySQL", 0.70));
        harness.mapper.setStatus(second.memoryId(), "DECAY");
        harness.mapper.log(first.memoryId(), "DUPLICATE_SKIP", "system", "", "", Timestamp.from(Instant.now()));

        MemoryMetrics metrics = harness.service.metrics(TEST_USER_ID);
        List<MemoryLogEntry> logs = harness.service.logs(first.memoryId(), TEST_USER_ID);

        assertEquals(1, metrics.statusCounts().get("ACTIVE"));
        assertEquals(1, metrics.statusCounts().get("DECAY"));
        assertEquals(1, metrics.actionCounts().get("DUPLICATE_SKIP"));
        assertEquals(0, metrics.recallHitCount());
        assertEquals(0.0, metrics.utilizationRate());
        assertEquals(0, metrics.conflictResolvedCount());
        assertEquals(0.0, metrics.conflictRate());
        assertTrue(logs.stream().anyMatch(log -> "DUPLICATE_SKIP".equals(log.action())));
    }

    @Test
    void metricsExposeRecallAndConflictFields() {
        MemoryHarness harness = new MemoryHarness();
        LongTermMemoryView first = harness.service.saveManual(request("preference", "回答用中文", 0.80));
        LongTermMemoryView second = harness.service.saveManual(request("fact", "项目使用 MySQL", 0.70));
        harness.mapper.log(first.memoryId(), "RECALL_HIT", "system", "", "", Timestamp.from(Instant.now()));
        harness.mapper.log(second.memoryId(), "CONFLICT_RESOLVED", "system", "", "", Timestamp.from(Instant.now()));
        harness.mapper.setStatus(second.memoryId(), "EXPIRED");

        MemoryMetrics metrics = harness.service.metrics(TEST_USER_ID);

        assertEquals(1, metrics.recallHitCount());
        assertEquals(1, metrics.conflictResolvedCount());
        assertEquals(1, metrics.expiredCount());
        assertTrue(metrics.utilizationRate() > 0);
        assertTrue(metrics.conflictRate() > 0);
    }

    @Test
    void newLowImportanceMemoryDoesNotDecayUntilItIsStale() {
        MemoryHarness harness = new MemoryHarness();
        LongTermMemoryView memory = harness.service.saveManual(request("other", "临时但可保留的信息", 0.20));

        Map<String, Integer> result = harness.service.runLifecycle(TEST_USER_ID);

        assertEquals(0, result.get("decayed"));
        assertEquals("ACTIVE", harness.mapper.status(memory.memoryId()));
    }

    @Test
    void clearMarksAllNonDeletedStatusesDeleted() {
        MemoryHarness harness = new MemoryHarness();
        LongTermMemoryView active = harness.service.saveManual(request("preference", "回答用中文", 0.80));
        LongTermMemoryView decay = harness.service.saveManual(request("fact", "项目使用 MySQL", 0.70));
        LongTermMemoryView expired = harness.service.saveManual(request("other", "过期信息", 0.30));
        harness.mapper.setStatus(decay.memoryId(), "DECAY");
        harness.mapper.setStatus(expired.memoryId(), "EXPIRED");

        int count = harness.service.clear(TEST_USER_ID);

        assertEquals(3, count);
        assertEquals("DELETED", harness.mapper.status(active.memoryId()));
        assertEquals("DELETED", harness.mapper.status(decay.memoryId()));
        assertEquals("DELETED", harness.mapper.status(expired.memoryId()));
    }

    @Test
    void retryPendingVectorsScansNonDefaultUsers() {
        MemoryHarness harness = new MemoryHarness();
        harness.vectorStore.failNextUpsert = true;
        LongTermMemoryView pending = harness.service.saveManual(new LongTermMemorySaveRequest(null, "非默认用户的待向量化记忆", "fact", 0.8, "user-2"));
        assertEquals("PENDING_VECTOR", harness.mapper.status(pending.memoryId()));

        harness.service.retryPendingVectors();

        assertEquals("ACTIVE", harness.mapper.status(pending.memoryId()));
        assertTrue(harness.mapper.actions(pending.memoryId()).contains("VECTOR_RETRY_SUCCESS"));
    }

    private static LongTermMemorySaveRequest request(String type, String content, double importance) {
        return new LongTermMemorySaveRequest(null, content, type, importance, TEST_USER_ID);
    }

    private static LongTermMemoryHit hit(long id, String content) {
        return hit(id, content, 0.9);
    }

    private static LongTermMemoryHit hit(long id, String content, double finalScore) {
        return new LongTermMemoryHit(id, "preference", content, content, 0.9, 0.8, finalScore, Instant.now());
    }

    private static LongTermMemoryRecord memoryRecord(long id, String status) {
        return new LongTermMemoryRecord(
                id,
                TEST_USER_ID,
                "preference",
                "测试记忆 " + id,
                "测试记忆 " + id,
                "vector-" + id,
                "memory_vectors",
                0.8,
                0.9,
                status,
                "global",
                "default",
                null,
                null,
                "manual",
                0,
                null,
                null,
                null,
                1,
                "{}",
                Instant.now(),
                Instant.now()
        );
    }

    private static final class MemoryHarness {
        private final RecordingMapper mapper = new RecordingMapper();
        private final RecordingVectorStore vectorStore = new RecordingVectorStore();
        private final LongTermMemoryService service;

        private MemoryHarness() {
            LongTermMemoryProperties properties = new LongTermMemoryProperties();
            properties.setEmbeddingProvider("local");
            properties.setEmbeddingDimensions(3);
            properties.setDuplicateScore(0.95);
            properties.extractor().deepseek().setApiKey("");
            properties.extractor().qwen().setApiKey("");
            MemoryRedisCache cache = mock(MemoryRedisCache.class);
            when(cache.get(anyString(), anyString(), anyInt(), anyDouble(), anyString(), anyString())).thenReturn(Optional.empty());
            Executor directExecutor = Runnable::run;
            service = new LongTermMemoryService(mapper.mapper, properties, cache, directExecutor, new RecordingEmbeddingModel(), vectorStore);
        }
    }

    private static final class RecordingEmbeddingModel implements MemoryEmbeddingModel {
        @Override
        public MemoryVector embed(String text) {
            return new MemoryVector(new double[] {1.0, 0.0, 0.0});
        }

        @Override
        public int dimensions() {
            return 3;
        }
    }

    private static final class RecordingVectorStore implements MemoryVectorStore {
        private Map<Long, Double> nextSearchScores = Map.of();
        private boolean failNextUpsert;

        @Override
        public String upsert(LongTermMemoryRecord memory, MemoryVector vector) {
            if (failNextUpsert) {
                failNextUpsert = false;
                throw new IllegalStateException("vector failed");
            }
            return "vector-" + memory.id();
        }

        @Override
        public List<MemoryVectorHit> search(String userId, String scopeType, String scopeId, MemoryVector vector, int topK) {
            return nextSearchScores.entrySet().stream()
                    .sorted(Map.Entry.<Long, Double>comparingByValue(Comparator.reverseOrder()))
                    .map(entry -> new MemoryVectorHit(entry.getKey(), entry.getValue()))
                    .limit(topK)
                    .toList();
        }

        @Override
        public void delete(long memoryId) {
        }
    }

    private static final class RecordingMapper {
        private final com.example.agentplatform.dao.chat.LongTermMemoryMapper mapper = mock(com.example.agentplatform.dao.chat.LongTermMemoryMapper.class);
        private final Map<Long, Map<String, Object>> memories = new LinkedHashMap<>();
        private final List<Map<String, Object>> logs = new ArrayList<>();
        private long nextId = 1;
        private long nextLogId = 1;
        private int insertCount;

        private RecordingMapper() {
            when(mapper.insertMemory(any())).thenAnswer(invocation -> insertMemory(invocation.getArgument(0)));
            when(mapper.findById(anyString(), anyLong())).thenAnswer(invocation -> findById(invocation.getArgument(0), invocation.getArgument(1)));
            when(mapper.list(anyString(), anyString())).thenAnswer(invocation -> list(invocation.getArgument(0), invocation.getArgument(1)));
            when(mapper.listPending(anyInt())).thenAnswer(invocation -> listPending(invocation.getArgument(0)));
            when(mapper.listAll(anyString())).thenAnswer(invocation -> listAll(invocation.getArgument(0)));
            when(mapper.listExpirable(anyString(), any())).thenAnswer(invocation -> listExpirable(invocation.getArgument(0), invocation.getArgument(1)));
            when(mapper.listStaleActive(anyString(), any(), anyDouble())).thenAnswer(invocation -> List.of());
            when(mapper.findRecallableByIds(anyString(), anyList())).thenAnswer(invocation -> findRecallableByIds(invocation.getArgument(0), invocation.getArgument(1)));
            when(mapper.findRecallableByIdsInScope(anyString(), anyString(), anyString(), anyList())).thenAnswer(invocation -> findRecallableByIds(invocation.getArgument(0), invocation.getArgument(3)));
            when(mapper.findActiveByIds(anyString(), anyList())).thenAnswer(invocation -> findRecallableByIds(invocation.getArgument(0), invocation.getArgument(1)));
            when(mapper.markActive(anyString(), anyLong(), anyString(), anyString(), any())).thenAnswer(invocation -> markActive(invocation.getArgument(0), invocation.getArgument(1), invocation.getArgument(2), invocation.getArgument(3), invocation.getArgument(4)));
            when(mapper.updateStatus(anyString(), anyLong(), anyString(), any(), any())).thenAnswer(invocation -> updateStatus(invocation.getArgument(0), invocation.getArgument(1), invocation.getArgument(2), invocation.getArgument(3), invocation.getArgument(4)));
            when(mapper.markExpiredBefore(anyString(), any())).thenAnswer(invocation -> markExpiredBefore(invocation.getArgument(0), invocation.getArgument(1)));
            when(mapper.decayStaleMemories(anyString(), any(), anyDouble(), any())).thenAnswer(invocation -> decayStale(invocation.getArgument(0), invocation.getArgument(1), invocation.getArgument(2), invocation.getArgument(3)));
            when(mapper.markDeleted(anyString(), anyLong(), any())).thenAnswer(invocation -> updateStatus(invocation.getArgument(0), invocation.getArgument(1), "DELETED", null, invocation.getArgument(2)));
            when(mapper.clear(anyString(), any())).thenAnswer(invocation -> clear(invocation.getArgument(0), invocation.getArgument(1)));
            when(mapper.touch(anyString(), anyList(), any(), any())).thenAnswer(invocation -> touch(invocation.getArgument(0), invocation.getArgument(1), invocation.getArgument(2), invocation.getArgument(3)));
            when(mapper.countByStatus(anyString())).thenAnswer(invocation -> countBy("status"));
            when(mapper.countLogActions(anyString())).thenAnswer(invocation -> countActions());
            when(mapper.logsByMemoryId(anyString(), anyLong())).thenAnswer(invocation -> logsByMemoryId(invocation.getArgument(0), invocation.getArgument(1)));
            when(mapper.settings(anyString())).thenAnswer(invocation -> {
                Map<String, Object> row = new HashMap<>();
                row.put("user_id", invocation.getArgument(0));
                row.put("enable_write", true);
                row.put("enable_recall", true);
                return List.of(row);
            });
            when(mapper.saveSettings(anyString(), anyBoolean(), anyBoolean(), any(), any())).thenReturn(1);
            when(mapper.log(anyLong(), anyString(), anyString(), anyString(), anyString(), any())).thenAnswer(invocation -> log(invocation.getArgument(0), invocation.getArgument(1), invocation.getArgument(2), invocation.getArgument(3), invocation.getArgument(4), invocation.getArgument(5)));
        }

        private int insertMemory(Object row) {
            long id = nextId++;
            set(row, "setId", id);
            Map<String, Object> memory = new HashMap<>();
            memory.put("id", id);
            memory.put("user_id", get(row, "getUserId"));
            memory.put("memory_type", get(row, "getMemoryType"));
            memory.put("content", get(row, "getContent"));
            memory.put("summary", get(row, "getSummary"));
            memory.put("vector_id", "");
            memory.put("collection_name", "");
            memory.put("importance_score", get(row, "getImportanceScore"));
            memory.put("confidence_score", get(row, "getConfidenceScore"));
            memory.put("status", "PENDING_VECTOR");
            memory.put("scope_type", get(row, "getScopeType"));
            memory.put("scope_id", get(row, "getScopeId"));
            memory.put("source_session_id", get(row, "getSourceSessionId"));
            memory.put("source_message_id", get(row, "getSourceMessageId"));
            memory.put("source_type", get(row, "getSourceType"));
            memory.put("access_count", 0);
            memory.put("last_access_time", null);
            memory.put("expire_time", get(row, "getExpireTime"));
            memory.put("replaced_by", null);
            memory.put("version", get(row, "getVersion"));
            memory.put("metadata", get(row, "getMetadata"));
            memory.put("create_time", get(row, "getCreateTime"));
            memory.put("update_time", get(row, "getUpdateTime"));
            memories.put(id, memory);
            insertCount++;
            return 1;
        }

        private List<Map<String, Object>> findById(String userId, long id) {
            Map<String, Object> memory = memories.get(id);
            return memory == null ? List.of() : List.of(memory);
        }

        private List<Map<String, Object>> list(String userId, String status) {
            return memories.values().stream()
                    .filter(row -> userId.equals(row.get("user_id")))
                    .filter(row -> status.equals(row.get("status")))
                    .toList();
        }

        private List<Map<String, Object>> listPending(int limit) {
            return memories.values().stream()
                    .filter(row -> "PENDING_VECTOR".equals(row.get("status")))
                    .limit(limit)
                    .toList();
        }

        private List<Map<String, Object>> listAll(String userId) {
            return memories.values().stream()
                    .filter(row -> userId.equals(row.get("user_id")))
                    .toList();
        }

        private List<Map<String, Object>> listExpirable(String userId, Timestamp now) {
            return memories.values().stream()
                    .filter(row -> "ACTIVE".equals(row.get("status")) || "DECAY".equals(row.get("status")))
                    .filter(row -> row.get("expire_time") instanceof Timestamp timestamp && !timestamp.after(now))
                    .toList();
        }

        private List<Map<String, Object>> findRecallableByIds(String userId, List<Long> ids) {
            return memories.values().stream()
                    .filter(row -> "ACTIVE".equals(row.get("status")) || "DECAY".equals(row.get("status")))
                    .filter(row -> ids.contains(row.get("id")))
                    .toList();
        }

        private int markActive(String userId, long id, String vectorId, String collectionName, Timestamp updateTime) {
            Map<String, Object> memory = memories.get(id);
            if (memory == null || !"PENDING_VECTOR".equals(memory.get("status"))) {
                return 0;
            }
            memory.put("status", "ACTIVE");
            memory.put("vector_id", vectorId);
            memory.put("collection_name", collectionName);
            memory.put("update_time", updateTime);
            return 1;
        }

        private int clear(String userId, Timestamp updateTime) {
            int count = 0;
            for (Map<String, Object> memory : memories.values()) {
                if (!"DELETED".equals(memory.get("status"))) {
                    memory.put("status", "DELETED");
                    memory.put("update_time", updateTime);
                    count++;
                }
            }
            return count;
        }

        private int updateStatus(String userId, long id, String status, Long replacedBy, Timestamp updateTime) {
            Map<String, Object> memory = memories.get(id);
            if (memory == null) {
                return 0;
            }
            memory.put("status", status);
            memory.put("replaced_by", replacedBy);
            memory.put("update_time", updateTime);
            return 1;
        }

        private int markExpiredBefore(String userId, Timestamp now) {
            int count = 0;
            for (Map<String, Object> memory : memories.values()) {
                Object expireTime = memory.get("expire_time");
                if ("ACTIVE".equals(memory.get("status")) && expireTime instanceof Timestamp timestamp && !timestamp.after(now)) {
                    memory.put("status", "EXPIRED");
                    memory.put("update_time", now);
                    count++;
                }
            }
            return count;
        }

        private int decayStale(String userId, Timestamp cutoff, double maxImportance, Timestamp updateTime) {
            return 0;
        }

        private int touch(String userId, List<Long> ids, Timestamp lastAccessTime, Timestamp updateTime) {
            ids.forEach(id -> {
                Map<String, Object> memory = memories.get(id);
                memory.put("access_count", ((Number) memory.get("access_count")).intValue() + 1);
                memory.put("last_access_time", lastAccessTime);
                memory.put("update_time", updateTime);
            });
            return ids.size();
        }

        private List<Map<String, Object>> countBy(String field) {
            Map<String, Long> counts = new LinkedHashMap<>();
            memories.values().forEach(row -> counts.merge(String.valueOf(row.get(field)), 1L, Long::sum));
            return counts.entrySet().stream().map(entry -> {
                Map<String, Object> row = new HashMap<>();
                row.put("name", entry.getKey());
                row.put("count", entry.getValue());
                return row;
            }).toList();
        }

        private List<Map<String, Object>> countActions() {
            Map<String, Long> counts = new LinkedHashMap<>();
            logs.forEach(row -> counts.merge(String.valueOf(row.get("action")), 1L, Long::sum));
            return counts.entrySet().stream().map(entry -> {
                Map<String, Object> row = new HashMap<>();
                row.put("name", entry.getKey());
                row.put("count", entry.getValue());
                return row;
            }).toList();
        }

        private List<Map<String, Object>> logsByMemoryId(String userId, long memoryId) {
            return logs.stream().filter(row -> memoryId == ((Number) row.get("memory_id")).longValue()).toList();
        }

        private int log(long memoryId, String action, String operator, String before, String after, Timestamp createTime) {
            Map<String, Object> row = new HashMap<>();
            row.put("id", nextLogId++);
            row.put("memory_id", memoryId);
            row.put("action", action);
            row.put("operator", operator);
            row.put("before_content", before);
            row.put("after_content", after);
            row.put("create_time", createTime);
            logs.add(row);
            return 1;
        }

        private String status(long id) {
            return String.valueOf(memories.get(id).get("status"));
        }

        private int accessCount(long id) {
            return ((Number) memories.get(id).get("access_count")).intValue();
        }

        private Long replacedBy(long id) {
            Object value = memories.get(id).get("replaced_by");
            return value == null ? null : ((Number) value).longValue();
        }

        private int version(long id) {
            return ((Number) memories.get(id).get("version")).intValue();
        }

        private List<String> actions(long memoryId) {
            return logsByMemoryId("demo-user", memoryId).stream().map(row -> String.valueOf(row.get("action"))).toList();
        }

        private void setStatus(long id, String status) {
            memories.get(id).put("status", status);
        }

        private void setExpireTime(long id, Instant expireTime) {
            memories.get(id).put("expire_time", Timestamp.from(expireTime));
        }

        private Object get(Object target, String methodName) {
            try {
                Method method = target.getClass().getDeclaredMethod(methodName);
                method.setAccessible(true);
                return method.invoke(target);
            } catch (Exception exception) {
                throw new IllegalStateException(exception);
            }
        }

        private void set(Object target, String methodName, Long value) {
            try {
                Method method = target.getClass().getDeclaredMethod(methodName, Long.class);
                method.setAccessible(true);
                method.invoke(target, value);
            } catch (Exception exception) {
                throw new IllegalStateException(exception);
            }
        }
    }
}
