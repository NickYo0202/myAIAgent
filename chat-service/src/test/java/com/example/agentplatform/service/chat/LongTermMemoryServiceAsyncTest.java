package com.example.agentplatform.dao.chat;

import com.example.agentplatform.domain.chat.ChatSession;
import com.example.agentplatform.domain.chat.LongTermMemoryRecord;
import com.example.agentplatform.domain.chat.MemoryVector;
import com.example.agentplatform.domain.chat.MemoryVectorHit;
import com.example.agentplatform.service.chat.LongTermMemoryProperties;
import com.example.agentplatform.service.chat.LongTermMemoryService;
import com.example.agentplatform.util.chat.embedding.MemoryEmbeddingModel;
import com.example.agentplatform.util.chat.redis.MemoryRedisCache;
import com.example.agentplatform.util.chat.vector.MemoryVectorStore;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.Executor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class LongTermMemoryServiceAsyncTest {
    private static final String TEST_USER_ID = "user-1";

    @Test
    void regularLongTermSignalSubmitsAsyncTask() {
        RecordingExecutor executor = new RecordingExecutor();
        RecordingMemoryMapper mapper = new RecordingMemoryMapper();
        RecordingVectorStore vectorStore = new RecordingVectorStore(false);
        LongTermMemoryService service = newService(mapper.mapper, executor, new RecordingEmbeddingModel(false), vectorStore);

        service.captureAfterChat(session(), "m-1", "我希望这个项目使用 Spring Boot 和 MySQL", "好的");

        assertEquals(1, executor.pendingCount());
        assertEquals(0, mapper.insertCount);

        executor.runNext();

        assertEquals(1, mapper.insertCount);
        assertEquals(1, vectorStore.upsertCount);
        assertEquals("ACTIVE", mapper.memoryStatus(1L));
    }

    @Test
    void explicitRememberMessageWritesMysqlSynchronouslyAndVectorizesAsync() {
        RecordingExecutor executor = new RecordingExecutor();
        RecordingMemoryMapper mapper = new RecordingMemoryMapper();
        RecordingVectorStore vectorStore = new RecordingVectorStore(false);
        LongTermMemoryService service = newService(mapper.mapper, executor, new RecordingEmbeddingModel(false), vectorStore);

        service.captureAfterChat(session(), "m-2", "请记住以后这个项目固定用 Qwen 做主模型", "已记住");

        assertEquals(1, mapper.insertCount);
        assertEquals("PENDING_VECTOR", mapper.memoryStatus(1L));
        assertEquals(0, vectorStore.upsertCount);
        assertEquals(1, executor.pendingCount());

        executor.runNext();

        assertEquals(1, vectorStore.upsertCount);
        assertEquals("ACTIVE", mapper.memoryStatus(1L));
    }

    @Test
    void vectorFailureKeepsPendingVectorForRetry() {
        RecordingExecutor executor = new RecordingExecutor();
        RecordingMemoryMapper mapper = new RecordingMemoryMapper();
        LongTermMemoryService service = newService(mapper.mapper, executor, new RecordingEmbeddingModel(false), new RecordingVectorStore(true));

        service.captureAfterChat(session(), "m-3", "请记住以后这个项目固定用本地 embedding", "已记住");

        executor.runNext();

        assertEquals("PENDING_VECTOR", mapper.memoryStatus(1L));
        assertTrue(mapper.actions.contains("VECTOR_PENDING"));
    }

    @Test
    void emptyDeepSeekConfigFallsBackToHeuristicCandidate() {
        RecordingExecutor executor = new RecordingExecutor();
        RecordingMemoryMapper mapper = new RecordingMemoryMapper();
        LongTermMemoryProperties properties = properties();
        properties.extractor().deepseek().setApiKey("");
        properties.extractor().qwen().setApiKey("");
        LongTermMemoryService service = new LongTermMemoryService(
                mapper.mapper,
                properties,
                redisCache(),
                executor,
                new RecordingEmbeddingModel(false),
                new RecordingVectorStore(false)
        );

        service.captureAfterChat(session(), "m-4", "请记住我的偏好是回答要简洁", "已记住");

        assertEquals(1, mapper.insertCount);
        assertEquals("请记住我的偏好是回答要简洁", mapper.memoryContent(1L));
    }

    private LongTermMemoryService newService(LongTermMemoryMapper mapper, Executor executor, MemoryEmbeddingModel embeddingModel, MemoryVectorStore vectorStore) {
        return new LongTermMemoryService(mapper, properties(), redisCache(), executor, embeddingModel, vectorStore);
    }

    private LongTermMemoryProperties properties() {
        LongTermMemoryProperties properties = new LongTermMemoryProperties();
        properties.setEmbeddingProvider("local");
        properties.setEmbeddingDimensions(3);
        properties.setDuplicateScore(0.95);
        properties.extractor().deepseek().setApiKey("");
        properties.extractor().qwen().setApiKey("");
        return properties;
    }

    private MemoryRedisCache redisCache() {
        MemoryRedisCache cache = mock(MemoryRedisCache.class);
        when(cache.get(anyString(), anyString(), anyInt(), anyDouble(), anyString(), anyString())).thenReturn(java.util.Optional.empty());
        return cache;
    }

    private ChatSession session() {
        return new ChatSession("s-1", "title", "summary", Instant.now(), Instant.now(), new ArrayList<>(), TEST_USER_ID);
    }

    private static final class RecordingExecutor implements Executor {
        private final Queue<Runnable> tasks = new ArrayDeque<>();

        @Override
        public void execute(Runnable command) {
            tasks.add(command);
        }

        int pendingCount() {
            return tasks.size();
        }

        void runNext() {
            Runnable task = tasks.poll();
            assertNotNull(task);
            task.run();
        }
    }

    private static final class RecordingEmbeddingModel implements MemoryEmbeddingModel {
        private final boolean fail;

        private RecordingEmbeddingModel(boolean fail) {
            this.fail = fail;
        }

        @Override
        public MemoryVector embed(String text) {
            if (fail) {
                throw new IllegalStateException("embed failed");
            }
            return new MemoryVector(new double[] {1.0, 0.0, 0.0});
        }

        @Override
        public int dimensions() {
            return 3;
        }
    }

    private static final class RecordingVectorStore implements MemoryVectorStore {
        private final boolean failUpsert;
        private int upsertCount;

        private RecordingVectorStore(boolean failUpsert) {
            this.failUpsert = failUpsert;
        }

        @Override
        public String upsert(LongTermMemoryRecord memory, MemoryVector vector) {
            upsertCount++;
            if (failUpsert) {
                throw new IllegalStateException("vector failed");
            }
            return "vector-" + memory.id();
        }

        @Override
        public List<MemoryVectorHit> search(String userId, String scopeType, String scopeId, MemoryVector vector, int topK) {
            return List.of();
        }

        @Override
        public void delete(long memoryId) {
        }
    }

    private static final class RecordingMemoryMapper {
        private final LongTermMemoryMapper mapper = mock(LongTermMemoryMapper.class);
        private final Map<Long, Map<String, Object>> memories = new LinkedHashMap<>();
        private final List<String> actions = new ArrayList<>();
        private long nextId = 1;
        private int insertCount;

        private RecordingMemoryMapper() {
            when(mapper.insertMemory(any())).thenAnswer(invocation -> insertMemory(invocation.getArgument(0)));
            when(mapper.findById(anyString(), anyLong())).thenAnswer(invocation -> findById(invocation.getArgument(0), (Long) invocation.getArgument(1)));
            when(mapper.list(anyString(), anyString())).thenAnswer(invocation -> list(invocation.getArgument(0), invocation.getArgument(1)));
            when(mapper.findActiveByIds(anyString(), anyList())).thenAnswer(invocation -> findActiveByIds(invocation.getArgument(0), invocation.getArgument(1)));
            when(mapper.findRecallableByIdsInScope(anyString(), anyString(), anyString(), anyList())).thenAnswer(invocation -> findActiveByIds(invocation.getArgument(0), invocation.getArgument(3)));
            when(mapper.markActive(anyString(), anyLong(), anyString(), anyString(), any())).thenAnswer(invocation -> markActive(invocation.getArgument(0), invocation.getArgument(1), invocation.getArgument(2), invocation.getArgument(3), invocation.getArgument(4)));
            when(mapper.markDeleted(anyString(), anyLong(), any())).thenReturn(0);
            when(mapper.clear(anyString(), any())).thenReturn(0);
            when(mapper.touch(anyString(), anyList(), any(), any())).thenReturn(0);
            when(mapper.settings(anyString())).thenAnswer(invocation -> {
                Map<String, Object> row = new HashMap<>();
                row.put("user_id", invocation.getArgument(0));
                row.put("enable_write", true);
                row.put("enable_recall", true);
                return List.of(row);
            });
            when(mapper.saveSettings(anyString(), anyBoolean(), anyBoolean(), any(), any())).thenReturn(1);
            when(mapper.log(anyLong(), anyString(), anyString(), anyString(), anyString(), any())).thenAnswer(invocation -> {
                actions.add(invocation.getArgument(1));
                return 1;
            });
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
                    .filter(row -> status.equals(row.get("status")))
                    .toList();
        }

        private List<Map<String, Object>> findActiveByIds(String userId, List<Long> ids) {
            return memories.values().stream()
                    .filter(row -> "ACTIVE".equals(row.get("status")))
                    .filter(row -> ids.contains(row.get("id")))
                    .toList();
        }

        private int markActive(String userId, long id, String vectorId, String collectionName, Timestamp updateTime) {
            Map<String, Object> memory = memories.get(id);
            if (memory == null) {
                return 0;
            }
            if (!"PENDING_VECTOR".equals(memory.get("status"))) {
                return 0;
            }
            memory.put("status", "ACTIVE");
            memory.put("vector_id", vectorId);
            memory.put("collection_name", collectionName);
            memory.put("update_time", updateTime);
            return 1;
        }

        String memoryStatus(long id) {
            return String.valueOf(memories.get(id).get("status"));
        }

        String memoryContent(long id) {
            return String.valueOf(memories.get(id).get("content"));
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
