package com.example.agentplatform.service.rag;

import com.example.agentplatform.domain.rag.ChunkHit;
import com.example.agentplatform.dao.rag.EvalCatalog;
import com.example.agentplatform.domain.rag.RagEvalDataset;
import com.example.agentplatform.domain.rag.RagEvalQuestion;
import com.example.agentplatform.domain.rag.RagEvalRun;
import com.example.agentplatform.domain.rag.RagEvalRunItem;
import com.example.agentplatform.domain.rag.RagEvaluationItem;
import com.example.agentplatform.domain.rag.RagEvaluationResult;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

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
    void parserReadsJsonObjectDataset() {
        String json = "{\"questions\":[{\"question\":\"有哪些项目\",\"expected_answer\":\"Nova-Market\",\"expected_chunk_ids\":\"c1;c2\",\"answer_keywords\":\"Nova-Market;Milvus\"}]}";

        List<RagEvalQuestion> questions = new RagEvalDatasetParser().parse("eval.json", json.getBytes(StandardCharsets.UTF_8));

        assertEquals(1, questions.size());
        assertEquals("有哪些项目", questions.get(0).question());
        assertEquals(List.of("c1", "c2"), questions.get(0).expectedChunkIds());
        assertEquals(List.of("Nova-Market", "Milvus"), questions.get(0).answerKeywords());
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

    @Test
    void scorerComputesPartialRecallAndFirstRelevantRank() {
        RagEvalQuestion question = new RagEvalQuestion("项目有哪些", List.of("c2", "c3"), List.of("Nova-Market"), "Nova-Market", "project");
        List<ChunkHit> hits = List.of(
                new ChunkHit("c1", "doc-1", "default", "工作经历", "resume.md", "工作经历", 0, 1, 0.9, 0.8, 0.7),
                new ChunkHit("c2", "doc-1", "default", "Nova-Market 项目", "resume.md", "项目经历", 0, 2, 0.4, 0.2, 0.1)
        );

        RagEvaluationItem item = new RagEvaluationScorer().score(question, hits, "Nova-Market");

        assertTrue(item.hit());
        assertEquals(2, item.firstRank());
        assertEquals(0.5, item.recall(), 0.0001);
        assertEquals(0.5, item.contextRecall(), 0.0001);
        assertEquals(0.5, item.contextPrecision(), 0.0001);
    }

    @Test
    void scorerUsesDeterministicJudgeFallbackForRefusalAndHallucination() {
        RagEvalQuestion question = new RagEvalQuestion("电话是多少", List.of("c1"), List.of("13800000000"), "13800000000", "contact");
        RagEvaluationScorer scorer = new RagEvaluationScorer();

        RagEvaluationItem refusal = scorer.score(question, List.of(), "不知道，知识库中没有检索到相关依据。");
        assertTrue(refusal.refused());
        assertFalse(refusal.hallucinated());
        assertEquals(1.0, refusal.faithfulness(), 0.0001);

        RagEvaluationItem hallucination = scorer.score(question, List.of(
                new ChunkHit("c1", "doc-1", "default", "电话：13800000000", "resume.md", "联系方式", 0, 1, 0.9, 0.8, 0.7)
        ), "候选人电话是 13999999999");
        assertFalse(hallucination.refused());
        assertTrue(hallucination.hallucinated());
    }

    @Test
    void evalCatalogPersistsRunsAndItemsWithoutMysql() {
        EvalCatalog catalog = EvalCatalog.fromEnv(null);
        RagEvalDataset dataset = catalog.createDataset("default", "回归评测", "", List.of(
                new RagEvalQuestion("电话是多少", List.of("c1"), List.of("13800000000"), "13800000000", "contact")
        ));
        RagEvalRun run = catalog.createRun(dataset.datasetId(), "default", "本地评测", Map.of("finalTopK", 5));
        RagEvalRunItem item = new RagEvalRunItem("item-1", run.runId(), "电话是多少", "13800000000", "13800000000",
                List.of("c1"), true, 1, 1.0, 1.0, 1.0, 1.0, false, false, "");

        catalog.completeRun(run.runId(), new RagEvaluationResult(1, 1.0, 1.0, 1.0, List.of(), 1.0, 1.0, 1.0, 1.0, 0.0, 0.0), List.of(item));

        assertEquals(1, catalog.datasets().size());
        assertEquals(1, catalog.questions(dataset.datasetId()).size());
        assertEquals("COMPLETED", catalog.run(run.runId()).orElseThrow().status());
        assertEquals(1.0, (Double) catalog.run(run.runId()).orElseThrow().metrics().get("hitRateAtK"), 0.0001);
        assertEquals(List.of(item), catalog.runItems(run.runId()));
    }
}
