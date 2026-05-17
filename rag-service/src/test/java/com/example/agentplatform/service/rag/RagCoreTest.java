package com.example.agentplatform.service.rag;

import com.example.agentplatform.controller.rag.*;
import com.example.agentplatform.service.rag.*;
import com.example.agentplatform.domain.rag.*;
import com.example.agentplatform.dao.rag.*;
import com.example.agentplatform.util.rag.bm25.*;
import com.example.agentplatform.util.rag.chunk.*;
import com.example.agentplatform.util.rag.embedding.*;
import com.example.agentplatform.util.rag.parser.*;
import com.example.agentplatform.util.rag.redis.*;
import com.example.agentplatform.util.rag.vector.*;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RagCoreTest {
    private static final String RESUME = """
            个人信息
            张三
            电话：13800000000
            专业技能
            熟悉 Java、Spring Boot、MySQL、Milvus、RAG。
            工作经历
            星河科技-JAVA开发 2022.03 - 2024.06
            云启智能-后端开发 2024.07 - 2025.09
            项目经历
            Nova-Market 2025.10 - 2025.12
            技术栈：Spring Boot、Milvus、MySQL
            核心职责：负责商品检索和知识库问答。
            DaaS-Platform 2024.01 - 2024.08
            技术栈：Java、Redis、RabbitMQ
            核心职责：负责数据服务和任务调度。
            """;

    @Test
    void structuredChunkerKeepsResumeProjectsAndWorkItems() {
        DocumentSource source = new DocumentSource("doc-1", "resume.md", "text/plain", RESUME, Instant.now());
        List<ChunkDraft> chunks = new Chunker().split(source, 512, 80);

        assertEquals(6, chunks.size());
        assertTrue(chunks.stream().anyMatch(chunk -> chunk.section().equals("项目经历") && chunk.content().contains("Nova-Market") && chunk.content().contains("技术栈")));
        assertTrue(chunks.stream().anyMatch(chunk -> chunk.section().equals("工作经历") && chunk.content().contains("云启智能")));
    }

    @Test
    void bm25SearchFindsExactKeywordChunk() {
        KnowledgeChunk phone = chunk("c1", "联系方式", "电话：13800000000");
        KnowledgeChunk project = chunk("c2", "项目经历", "Nova-Market 负责商品检索和知识库问答");
        Bm25Index index = new Bm25Index();
        index.rebuild(List.of(phone, project));

        List<ScoredChunk> hits = index.search("电话是多少", 2);

        assertFalse(hits.isEmpty());
        assertEquals("c1", hits.get(0).chunk().id());
    }

    @Test
    void deterministicResumeAnswersDifferentiateFacts() {
        DocumentSource source = new DocumentSource("doc-1", "resume.md", "text/plain", RESUME, Instant.now());
        List<KnowledgeChunk> chunks = new Chunker().split(source, 512, 80).stream()
                .map(draft -> new KnowledgeChunk(java.util.UUID.randomUUID().toString(), "doc-1", "default", "resume.md", draft.title(), draft.section(), 0, 1, draft.content(), draft.tags(), draft.tokenCount(), draft.metadata(), "", "", 0.9))
                .toList();
        RagAnswerGenerator generator = new RagAnswerGenerator("extractive");

        String latest = generator.generate("最新的项目是哪个？", chunks);
        String workCount = generator.generate("有几段工作经历？", chunks);

        assertTrue(latest.contains("Nova-Market"));
        assertTrue(workCount.contains("2 段工作经历"));
        assertNotEquals(latest, workCount);
    }

    @Test
    void cachedEmbeddingModelReadsAndWritesThroughCache() {
        CountingEmbeddingModel delegate = new CountingEmbeddingModel();
        InMemoryRagRedisCache cache = new InMemoryRagRedisCache();
        CachedEmbeddingModel model = new CachedEmbeddingModel(delegate, cache, "test-model");

        Vector first = model.embed("同一个问题");
        Vector second = model.embed("同一个问题");

        assertArrayEquals(first.values(), second.values());
        assertEquals(1, delegate.calls);
        assertEquals(1, cache.puts);
    }

    @Test
    void retrieveCacheKeyChangesWhenKbVersionChanges() {
        InMemoryRagRedisCache cache = new InMemoryRagRedisCache();
        List<ChunkHit> hits = List.of(new ChunkHit("c1", "doc-1", "default", "Redis 缓存", "doc.md", "正文", 0, 1, 0.8, 0.2, 0.7));

        cache.putRetrieve("default", "Redis 怎么设计", 20, 20, 5, hits);
        assertTrue(cache.getRetrieve("default", "Redis 怎么设计", 20, 20, 5).isPresent());

        cache.incrementKbVersion("default");

        assertTrue(cache.getRetrieve("default", "Redis 怎么设计", 20, 20, 5).isEmpty());
    }

    private KnowledgeChunk chunk(String id, String section, String content) {
        return new KnowledgeChunk(id, "doc-1", "default", "resume.md", "resume.md", section, 0, 1, content, List.of(), 10, Map.of(), id, "", 0);
    }

    private static final class CountingEmbeddingModel implements EmbeddingModel {
        private int calls = 0;

        @Override
        public Vector embed(String text) {
            calls++;
            return new Vector(new double[]{text.length(), calls});
        }

        @Override
        public int dimensions() {
            return 2;
        }
    }

    private static final class InMemoryRagRedisCache extends RagRedisCache {
        private final Map<String, Vector> embeddings = new java.util.HashMap<>();
        private final Map<String, List<ChunkHit>> retrieveResults = new java.util.HashMap<>();
        private final Map<String, Long> versions = new java.util.HashMap<>();
        private int puts = 0;

        InMemoryRagRedisCache() {
            super(emptyRedisProvider(), new com.fasterxml.jackson.databind.ObjectMapper(), new com.example.agentplatform.common.redis.AgentRedisProperties());
        }

        @Override
        public java.util.Optional<Vector> getEmbedding(String model, String text) {
            return java.util.Optional.ofNullable(embeddings.get(model + "|" + text));
        }

        @Override
        public void putEmbedding(String model, String text, Vector vector) {
            puts++;
            embeddings.put(model + "|" + text, vector);
        }

        @Override
        public java.util.Optional<List<ChunkHit>> getRetrieve(String kbId, String query, int vectorTopN, int keywordTopN, int finalTopK) {
            return java.util.Optional.ofNullable(retrieveResults.get(retrieveKey(kbId, query, vectorTopN, keywordTopN, finalTopK)));
        }

        @Override
        public void putRetrieve(String kbId, String query, int vectorTopN, int keywordTopN, int finalTopK, List<ChunkHit> hits) {
            retrieveResults.put(retrieveKey(kbId, query, vectorTopN, keywordTopN, finalTopK), hits);
        }

        @Override
        public void incrementKbVersion(String kbId) {
            versions.put(kbId, versions.getOrDefault(kbId, 1L) + 1);
        }

        private String retrieveKey(String kbId, String query, int vectorTopN, int keywordTopN, int finalTopK) {
            return kbId + "|" + versions.getOrDefault(kbId, 1L) + "|" + query + "|" + vectorTopN + "|" + keywordTopN + "|" + finalTopK;
        }

        private static org.springframework.beans.factory.ObjectProvider<org.springframework.data.redis.core.StringRedisTemplate> emptyRedisProvider() {
            return new org.springframework.beans.factory.ObjectProvider<>() {
                @Override
                public org.springframework.data.redis.core.StringRedisTemplate getObject(Object... args) {
                    return null;
                }

                @Override
                public org.springframework.data.redis.core.StringRedisTemplate getIfAvailable() {
                    return null;
                }

                @Override
                public org.springframework.data.redis.core.StringRedisTemplate getIfUnique() {
                    return null;
                }

                @Override
                public org.springframework.data.redis.core.StringRedisTemplate getObject() {
                    return null;
                }
            };
        }
    }
}
