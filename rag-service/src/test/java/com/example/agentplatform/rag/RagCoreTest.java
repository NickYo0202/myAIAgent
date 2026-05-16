package com.example.agentplatform.rag;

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

    private KnowledgeChunk chunk(String id, String section, String content) {
        return new KnowledgeChunk(id, "doc-1", "default", "resume.md", "resume.md", section, 0, 1, content, List.of(), 10, Map.of(), id, "", 0);
    }
}
