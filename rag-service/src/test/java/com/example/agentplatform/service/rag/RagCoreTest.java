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

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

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
    void genericChunkerPreservesResumeFactsWithoutDomainTags() {
        DocumentSource source = new DocumentSource("doc-1", "resume.md", "text/plain", RESUME, Instant.now());
        List<ChunkDraft> chunks = new Chunker().split(source, 512, 80);

        assertFalse(chunks.isEmpty());
        assertTrue(chunks.stream().noneMatch(chunk -> chunk.tags().contains("resume")));
        String preservedContent = chunks.stream().map(ChunkDraft::content).reduce("", (left, right) -> left + "\n" + right);
        assertTrue(preservedContent.contains("Nova-Market"));
        assertTrue(preservedContent.contains("云启智能"));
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
    void promptServiceFailureFallsBackToHardcodedRagPrompt() {
        KnowledgeChunk source = chunk("c1", "项目经历", "Nova-Market 负责商品检索和知识库问答");
        RagAnswerGenerator generator = new RagAnswerGenerator("llm", "http://127.0.0.1:1/api/prompts");

        String prompt = generator.ragPrompt("Nova-Market 是什么？", List.of(source));

        assertTrue(prompt.contains("你是企业知识库 RAG 助手"));
        assertTrue(prompt.contains("Nova-Market 是什么？"));
        assertTrue(prompt.contains("[resume.md:1] Nova-Market"));
    }

    @Test
    void managedPromptRequestForwardsAuthorizationHeader() throws Exception {
        AtomicReference<String> authorization = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/prompts/render", exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] response = "{\"code\":0,\"message\":\"success\",\"data\":{\"renderedPrompt\":\"managed prompt\"}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            KnowledgeChunk source = chunk("c1", "项目经历", "Nova-Market 负责商品检索和知识库问答");
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/prompts";
            RagAnswerGenerator generator = new RagAnswerGenerator("llm", baseUrl);

            String prompt = generator.ragPrompt("Nova-Market 是什么？", List.of(source), "Bearer test-token");

            assertEquals("managed prompt", prompt);
            assertEquals("Bearer test-token", authorization.get());
        } finally {
            server.stop(0);
        }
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

    @Test
    void rrfFusesDenseAndBm25RanksByChunkId() {
        KnowledgeChunk denseFirst = chunk("c1", "项目经历", "Milvus 向量检索").withScore(0.90);
        KnowledgeChunk shared = chunk("c2", "项目经历", "Redis 缓存和检索").withScore(0.80);
        ChunkHit bm25First = hit("c2", 0.70, 3.0, 3.0);
        ChunkHit bm25Second = hit("c3", 0.0, 2.0, 2.0);

        List<ChunkHit> hits = new RrfFusion(60).fuse(List.of(denseFirst, shared), List.of(bm25First, bm25Second));

        assertEquals("c2", hits.get(0).chunkId());
        assertEquals(0.80, hits.get(0).vectorScore(), 0.0001);
        assertEquals(3.0, hits.get(0).keywordScore(), 0.0001);
        assertEquals((1.0 / 62) + (1.0 / 61), hits.get(0).rerankScore(), 0.0001);
    }

    @Test
    void rrfKeepsDenseOnlyAndBm25OnlyChunks() {
        KnowledgeChunk denseOnly = chunk("dense", "正文", "只有向量召回").withScore(0.60);
        ChunkHit bm25Only = hit("bm25", 0.0, 2.5, 2.5);

        List<ChunkHit> hits = new RrfFusion(60).fuse(List.of(denseOnly), List.of(bm25Only));

        assertTrue(hits.stream().anyMatch(hit -> hit.chunkId().equals("dense") && hit.vectorScore() > 0 && hit.keywordScore() == 0));
        assertTrue(hits.stream().anyMatch(hit -> hit.chunkId().equals("bm25") && hit.vectorScore() == 0 && hit.keywordScore() > 0));
    }

    @Test
    void rerankerSuccessReordersByRerankerScore() {
        List<ChunkHit> rrfHits = List.of(
                hit("c1", 0.9, 0.0, 0.020),
                hit("c2", 0.7, 1.0, 0.019)
        );
        RagReranker reranker = (query, documents) -> List.of(
                new RerankResult(1, 0.95),
                new RerankResult(0, 0.10)
        );

        List<ChunkHit> hits = new RagRerankSupport().rerankOrFallback("Redis", rrfHits, true, 40, reranker);

        assertEquals("c2", hits.get(0).chunkId());
        assertEquals(0.95, hits.get(0).rerankScore(), 0.0001);
    }

    @Test
    void rerankerExceptionFallsBackToRrfOrder() {
        List<ChunkHit> rrfHits = List.of(
                hit("c1", 0.9, 0.0, 0.020),
                hit("c2", 0.7, 1.0, 0.019)
        );
        RagReranker reranker = (query, documents) -> {
            throw new IllegalStateException("timeout");
        };

        List<ChunkHit> hits = new RagRerankSupport().rerankOrFallback("Redis", rrfHits, true, 40, reranker);

        assertSame(rrfHits, hits);
        assertEquals("c1", hits.get(0).chunkId());
    }

    @Test
    void retrieveCacheKeyIncludesRrfAndRerankerConfig() {
        InMemoryRagRedisCache cache = new InMemoryRagRedisCache();
        List<ChunkHit> hits = List.of(hit("c1", 0.8, 0.2, 0.7));
        RagRetrieveCacheConfig rrfWithReranker = RagRetrieveCacheConfig.rrf(60, true, "bge-reranker-base");
        RagRetrieveCacheConfig rrfWithoutReranker = RagRetrieveCacheConfig.rrf(60, false, "bge-reranker-base");
        RagRetrieveCacheConfig otherRrfK = RagRetrieveCacheConfig.rrf(80, true, "bge-reranker-base");

        cache.putRetrieve("default", "Redis 怎么设计", 20, 20, 5, hits, rrfWithReranker);

        assertTrue(cache.getRetrieve("default", "Redis 怎么设计", 20, 20, 5, rrfWithReranker).isPresent());
        assertTrue(cache.getRetrieve("default", "Redis 怎么设计", 20, 20, 5, rrfWithoutReranker).isEmpty());
        assertTrue(cache.getRetrieve("default", "Redis 怎么设计", 20, 20, 5, otherRrfK).isEmpty());
        assertTrue(cache.getRetrieve("default", "Redis 怎么设计", 20, 20, 5).isEmpty());
    }

    @Test
    void activeGenerationChangeCannotReusePreviousRetrieveCache() {
        InMemoryRagRedisCache cache = new InMemoryRagRedisCache();
        KnowledgeBase knowledgeBase = new KnowledgeBase(
                new Chunker(),
                new LocalEmbeddingModel(),
                new InMemoryVectorStore(new SimpleReranker()),
                DocumentCatalog.inMemory(),
                ChunkCatalog.inMemory(),
                EvalCatalog.fromEnv(null),
                120, 0, 0.7, 0.3, 0.0, cache);
        Instant now = Instant.parse("2026-07-24T00:00:00Z");
        DocumentSummary firstDocument = new DocumentSummary(
                "doc-cache", "cache.md", "text/markdown", 1, now,
                "user-a", "PRIVATE", "READY", "job-1", 1, true, "generation-1", now);
        KnowledgeChunk firstChunk = activeChild(
                "child-1", "generation-1", "AlphaGeneration cache content");
        knowledgeBase.replaceOwnerSnapshot("user-a", List.of(firstDocument), List.of(firstChunk));
        RetrieveRequest request = new RetrieveRequest(
                null, "default", null, "AlphaGeneration", "AlphaGeneration", 20, 20, 5);

        assertFalse(knowledgeBase.retrieve("user-a", request).isEmpty());

        DocumentSummary secondDocument = new DocumentSummary(
                "doc-cache", "cache.md", "text/markdown", 1, now,
                "user-a", "PRIVATE", "READY", "job-2", 2, true, "generation-2", now.plusSeconds(1));
        KnowledgeChunk secondChunk = activeChild(
                "child-2", "generation-2", "BetaGeneration replacement content");
        knowledgeBase.replaceOwnerSnapshot("user-a", List.of(secondDocument), List.of(secondChunk));

        assertTrue(knowledgeBase.retrieve("user-a", request).isEmpty());
    }

    @Test
    void knowledgeBaseIsolatesDocumentsRetrieveAndDeleteByOwner() {
        KnowledgeBase knowledgeBase = isolatedKnowledgeBase();
        DocumentIngestResult userADoc = knowledgeBase.ingest(new DocumentSource("doc-a", "a.md", "text/plain",
                "AlphaOnly 用户 A 的私有知识。", Instant.now()), "user-a");
        DocumentIngestResult userBDoc = knowledgeBase.ingest(new DocumentSource("doc-b", "b.md", "text/plain",
                "BetaOnly 用户 B 的私有知识。", Instant.now()), "user-b");

        assertEquals(List.of(userADoc.documentId()), knowledgeBase.documents("user-a").stream().map(DocumentSummary::documentId).toList());
        assertEquals(List.of(userBDoc.documentId()), knowledgeBase.documents("user-b").stream().map(DocumentSummary::documentId).toList());
        assertTrue(knowledgeBase.allChunks("user-a").stream().allMatch(chunk -> chunk.ownerUserId().equals("user-a")));

        List<ChunkHit> forgedUserIdHits = knowledgeBase.retrieve("user-a",
                new RetrieveRequest("user-b", "default", null, "BetaOnly", "BetaOnly", 20, 20, 5));
        assertTrue(forgedUserIdHits.stream().noneMatch(hit -> hit.docId().equals(userBDoc.documentId())));

        assertThrows(IllegalArgumentException.class, () -> knowledgeBase.delete("user-a", userBDoc.documentId()));
        knowledgeBase.delete("user-b", userBDoc.documentId());
        assertTrue(knowledgeBase.documents("user-b").isEmpty());
        assertEquals(List.of(userADoc.documentId()), knowledgeBase.documents("user-a").stream().map(DocumentSummary::documentId).toList());
    }

    @Test
    void bm25CandidateLimitIsAppliedInsideOwnerAndKnowledgeBaseScope() {
        KnowledgeBase knowledgeBase = isolatedKnowledgeBase();
        Instant now = Instant.parse("2026-07-24T00:00:00Z");
        DocumentSummary targetDocument = activeDocument(
                "target-doc", "user-a", "private-kb", "target-generation", now);
        KnowledgeChunk target = scopedChild(
                "target-child", "target-doc", "user-a", "private-kb",
                "target-generation", "TenantBoundary target answer");
        knowledgeBase.replaceOwnerSnapshot("user-a", List.of(targetDocument), List.of(target));

        List<DocumentSummary> noisyDocuments = new java.util.ArrayList<>();
        List<KnowledgeChunk> noisyChunks = new java.util.ArrayList<>();
        for (int index = 0; index < 40; index++) {
            String documentId = "noise-doc-" + index;
            noisyDocuments.add(activeDocument(
                    documentId, "user-b", "private-kb", "noise-generation", now));
            noisyChunks.add(scopedChild(
                    "noise-child-" + index, documentId, "user-b", "private-kb",
                    "noise-generation", "TenantBoundary ".repeat(100) + "noise"));
        }
        knowledgeBase.replaceOwnerSnapshot("user-b", noisyDocuments, noisyChunks);

        List<ChunkHit> hits = knowledgeBase.retrieve("user-a", new RetrieveRequest(
                null, "private-kb", null, "TenantBoundary", "TenantBoundary", 1, 20, 5));

        assertEquals(List.of("target-child"), hits.stream().map(ChunkHit::chunkId).toList());
    }

    @Test
    void answerContextExpandsParentButKeepsChildCitationIdentity() {
        KnowledgeBase knowledgeBase = isolatedKnowledgeBase();
        Instant now = Instant.parse("2026-07-24T00:00:00Z");
        DocumentSummary document = new DocumentSummary(
                "doc-parent", "guide.md", "text/markdown", 1, now,
                "user-a", "PRIVATE", "READY", "job-1", 1, true, "generation-1", now);
        KnowledgeChunk parent = new KnowledgeChunk(
                "parent-1", "doc-parent", "default", "guide.md", "Guide", "Architecture",
                1, 1, "Parent context contains deployment, recovery, and consistency details.",
                List.of(), 10, Map.of(), "parent-vector", "", 0,
                "user-a", "PRIVATE", "generation-1", "PARENT", "", 1,
                "md:block-1", "", "structured-parser-v2", "hierarchical-chunker-v2", 1, 3);
        KnowledgeChunk child = new KnowledgeChunk(
                "child-1", "doc-parent", "default", "guide.md", "Guide", "Architecture",
                1, 1, "consistency details", List.of(), 3, Map.of(), "child-vector", "", 0.9,
                "user-a", "PRIVATE", "generation-1", "CHILD", "parent-1", 1,
                "md:block-2", "guide.md\nGuide > Architecture\nconsistency details",
                "structured-parser-v2", "hierarchical-chunker-v2", 2, 2);
        knowledgeBase.replaceOwnerSnapshot("user-a", List.of(document), List.of(parent, child));
        ChunkHit hit = new ChunkHit(
                "child-1", "doc-parent", "default", child.content(), "guide.md", "Architecture",
                1, 1, 0.9, 0.1, 0.8);

        List<KnowledgeChunk> context = knowledgeBase.answerContext(List.of(hit));

        assertEquals(1, context.size());
        assertEquals("child-1", context.get(0).id());
        assertEquals(parent.content(), context.get(0).content());
    }

    private KnowledgeChunk chunk(String id, String section, String content) {
        return new KnowledgeChunk(id, "doc-1", "default", "resume.md", "resume.md", section, 0, 1, content, List.of(), 10, Map.of(), id, "", 0);
    }

    private KnowledgeChunk activeChild(String id, String generationId, String content) {
        return new KnowledgeChunk(
                id, "doc-cache", "default", "cache.md", "Cache", "Body",
                0, 1, content, List.of(), Math.max(1, Tokenizer.tokens(content).size()), Map.of(),
                generationId + "-" + id, "", 0.8, "user-a", "PRIVATE", generationId,
                "CHILD", "parent-" + generationId, 0, "md:block-1", content,
                "structured-parser-v2", "hierarchical-chunker-v2", 1, 1);
    }

    private DocumentSummary activeDocument(String documentId,
                                           String owner,
                                           String kbId,
                                           String generationId,
                                           Instant now) {
        return new DocumentSummary(
                documentId, documentId + ".md", "text/markdown", 1, now,
                owner, "PRIVATE", "READY", "job-" + documentId, 1, true, generationId, now);
    }

    private KnowledgeChunk scopedChild(String id,
                                       String documentId,
                                       String owner,
                                       String kbId,
                                       String generationId,
                                       String content) {
        return new KnowledgeChunk(
                id, documentId, kbId, documentId + ".md", "Guide", "Body",
                0, 1, content, List.of(), Math.max(1, Tokenizer.tokens(content).size()), Map.of(),
                generationId + "-" + id, "", 0.8, owner, "PRIVATE", generationId,
                "CHILD", "parent-" + id, 0, "md:block-1", content,
                "structured-parser-v2", "hierarchical-chunker-v2", 1, 1);
    }

    private KnowledgeBase isolatedKnowledgeBase() {
        return new KnowledgeBase(
                new Chunker(),
                new LocalEmbeddingModel(),
                new InMemoryVectorStore(new SimpleReranker()),
                DocumentCatalog.inMemory(),
                ChunkCatalog.inMemory(),
                EvalCatalog.fromEnv(null),
                120,
                0,
                0.7,
                0.3,
                0.0,
                new InMemoryRagRedisCache()
        );
    }

    private ChunkHit hit(String id, double vectorScore, double keywordScore, double rerankScore) {
        return new ChunkHit(id, "doc-1", "default", id + " content", "resume.md", "正文", 0, 1, vectorScore, keywordScore, rerankScore);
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
            return getRetrieve(kbId, query, vectorTopN, keywordTopN, finalTopK, RagRetrieveCacheConfig.legacyWeighted());
        }

        @Override
        public java.util.Optional<List<ChunkHit>> getRetrieve(String kbId, String query, int vectorTopN, int keywordTopN, int finalTopK, RagRetrieveCacheConfig config) {
            return java.util.Optional.ofNullable(retrieveResults.get(retrieveKey(kbId, query, vectorTopN, keywordTopN, finalTopK, config)));
        }

        @Override
        public void putRetrieve(String kbId, String query, int vectorTopN, int keywordTopN, int finalTopK, List<ChunkHit> hits) {
            putRetrieve(kbId, query, vectorTopN, keywordTopN, finalTopK, hits, RagRetrieveCacheConfig.legacyWeighted());
        }

        @Override
        public void putRetrieve(String kbId, String query, int vectorTopN, int keywordTopN, int finalTopK, List<ChunkHit> hits, RagRetrieveCacheConfig config) {
            retrieveResults.put(retrieveKey(kbId, query, vectorTopN, keywordTopN, finalTopK, config), hits);
        }

        @Override
        public void incrementKbVersion(String kbId) {
            versions.put(kbId, versions.getOrDefault(kbId, 1L) + 1);
        }

        private String retrieveKey(String kbId, String query, int vectorTopN, int keywordTopN, int finalTopK) {
            return retrieveKey(kbId, query, vectorTopN, keywordTopN, finalTopK, RagRetrieveCacheConfig.legacyWeighted());
        }

        private String retrieveKey(String kbId, String query, int vectorTopN, int keywordTopN, int finalTopK, RagRetrieveCacheConfig config) {
            return kbId + "|" + versions.getOrDefault(kbId, 1L) + "|" + query + "|" + vectorTopN + "|" + keywordTopN + "|" + finalTopK + "|" + config.fusionMode() + "|" + config.rrfK() + "|" + config.rerankerEnabled() + "|" + config.rerankerModel();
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
