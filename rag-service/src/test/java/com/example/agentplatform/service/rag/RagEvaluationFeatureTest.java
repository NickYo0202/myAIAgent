package com.example.agentplatform.service.rag;

import com.example.agentplatform.domain.rag.ChunkHit;
import com.example.agentplatform.domain.rag.RagEvalQuestion;
import com.example.agentplatform.domain.rag.RagEvaluationItem;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RagEvaluationFeatureTest {
    @Test
    void parserReadsCsvDatasetWithExpectedAnswerAndKeywords() {
        String csv = "question,expected_answer,expected_chunk_ids,answer_keywords,category\n" +
                "电话是多少,13800000000,c1,电话;13800000000,contact\n";

        List<RagEvalQuestion> questions = new RagEvalDatasetParser().parse("eval.csv", csv.getBytes(StandardCharsets.UTF_8));

        assertEquals(1, questions.size());
        assertEquals("电话是多少", questions.get(0).question());
        assertEquals("13800000000", questions.get(0).expectedAnswer());
        assertEquals(List.of("c1"), questions.get(0).expectedChunkIds());
        assertEquals(List.of("电话", "13800000000"), questions.get(0).answerKeywords());
        assertEquals("contact", questions.get(0).category());
    }

    @Test
    void parserReadsJsonDataset() {
        String json = "[{\"question\":\"有哪些项目\",\"expectedAnswer\":\"Nova-Market\",\"expectedChunkIds\":[\"c1\"],\"answerKeywords\":[\"Nova-Market\"]}]";

        List<RagEvalQuestion> questions = new RagEvalDatasetParser().parse("eval.json", json.getBytes(StandardCharsets.UTF_8));

        assertEquals(1, questions.size());
        assertEquals("有哪些项目", questions.get(0).question());
        assertEquals(List.of("c1"), questions.get(0).expectedChunkIds());
        assertEquals(List.of("Nova-Market"), questions.get(0).answerKeywords());
    }

    @Test
    void scorerComputesRetrievalAndAnswerMetrics() {
        RagEvalQuestion question = new RagEvalQuestion("电话是多少", List.of("c1"), List.of("13800000000"), "13800000000", "contact");
        List<ChunkHit> hits = List.of(
                new ChunkHit("c1", "doc-1", "default", "电话：13800000000", "resume.md", "联系方式", 0, 1, 0.9, 0.8, 0.7),
                new ChunkHit("c2", "doc-1", "default", "项目经历 Nova-Market", "resume.md", "项目经历", 0, 2, 0.4, 0.2, 0.1)
        );

        RagEvaluationItem item = new RagEvaluationScorer().score(question, hits, "13800000000");

        assertTrue(item.hit());
        assertEquals(1, item.firstRank());
        assertEquals(1.0, item.contextRecall(), 0.0001);
        assertEquals(0.5, item.contextPrecision(), 0.0001);
        assertEquals(1.0, item.answerRelevancy(), 0.0001);
        assertFalse(item.refused());
    }
}
