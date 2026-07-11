package com.example.agentplatform.service.rag;

import com.example.agentplatform.domain.rag.ChunkHit;
import com.example.agentplatform.dao.rag.EvalCatalog;
import com.example.agentplatform.domain.rag.RagEvalDataset;
import com.example.agentplatform.domain.rag.RagEvalQuestion;
import com.example.agentplatform.domain.rag.RagEvalRun;
import com.example.agentplatform.domain.rag.RagEvalRunComparison;
import com.example.agentplatform.domain.rag.RagEvalRunItem;
import com.example.agentplatform.domain.rag.RagEvalTrend;
import com.example.agentplatform.domain.rag.RagEvaluationItem;
import com.example.agentplatform.domain.rag.RagEvaluationResult;
import com.example.agentplatform.controller.rag.RagEvalRunRequest;
import com.example.agentplatform.dao.rag.ChunkCatalog;
import com.example.agentplatform.dao.rag.DocumentCatalog;
import com.example.agentplatform.domain.rag.Vector;
import com.example.agentplatform.util.rag.bm25.SimpleReranker;
import com.example.agentplatform.util.rag.chunk.Chunker;
import com.example.agentplatform.util.rag.embedding.EmbeddingModel;
import com.example.agentplatform.util.rag.vector.InMemoryVectorStore;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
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

    @Test
    void evaluationResultPassesWhenDefaultThresholdsAreMet() {
        RagEvaluationResult result = new RagEvaluationResult(1, 1.0, 1.0, 1.0, List.of(), 0.80, 0.75, 0.85, 0.80, 0.0, 0.0);

        assertTrue(result.passed());
        assertTrue(result.failureReasons().isEmpty());
        assertEquals(0.80, result.thresholds().get("faithfulness"), 0.0001);
        assertEquals("rag-eval-v1", result.strategyVersion());
    }

    @Test
    void evaluationResultDiagnosesLowFaithfulnessAsHallucination() {
        RagEvaluationResult result = new RagEvaluationResult(1, 1.0, 1.0, 1.0, List.of(), 0.9, 0.9, 0.9, 0.5, 1.0, 0.0);

        assertFalse(result.passed());
        assertTrue(result.failureReasons().stream().anyMatch(reason -> reason.contains("faithfulness")));
        assertTrue(result.diagnosis().stream().anyMatch(reason -> reason.contains("幻觉问题")));
    }

    @Test
    void evaluationResultDiagnosesLowContextRecallAsRetrievalRecallIssue() {
        RagEvaluationResult result = new RagEvaluationResult(1, 1.0, 0.5, 1.0, List.of(), 0.9, 0.5, 0.9, 0.9, 0.0, 0.0);

        assertFalse(result.passed());
        assertTrue(result.failureReasons().stream().anyMatch(reason -> reason.contains("contextRecall")));
        assertTrue(result.diagnosis().stream().anyMatch(reason -> reason.contains("检索召回问题")));
    }

    @Test
    void evalCatalogReturnsTrendsByTime() {
        EvalCatalog catalog = EvalCatalog.fromEnv(null);
        RagEvalDataset dataset = catalog.createDataset("default", "趋势评测", "", List.of(
                new RagEvalQuestion("电话是多少", List.of("c1"), List.of("13800000000"), "13800000000", "contact")
        ));
        RagEvalRun older = catalog.createRun(dataset.datasetId(), "default", "older", Map.of("finalTopK", 5));
        catalog.completeRun(older.runId(), new RagEvaluationResult(1, 1.0, 1.0, 1.0, List.of(), 1.0, 1.0, 1.0, 1.0, 0.0, 0.0), List.of());
        RagEvalRun newer = catalog.createRun(dataset.datasetId(), "default", "newer", Map.of("finalTopK", 5));
        catalog.completeRun(newer.runId(), new RagEvaluationResult(1, 0.8, 0.8, 0.8, List.of(), 0.8, 0.8, 0.9, 0.9, 0.0, 0.0), List.of());

        RagEvalTrend trend = catalog.trends(dataset.datasetId(), 2);

        assertEquals(dataset.datasetId(), trend.datasetId());
        assertEquals(2, trend.points().size());
        assertEquals(newer.runId(), trend.points().get(0).runId());
        assertEquals(older.runId(), trend.points().get(1).runId());
    }

    @Test
    void evalCatalogCompareReportsDegradedMetrics() {
        EvalCatalog catalog = EvalCatalog.fromEnv(null);
        RagEvalDataset dataset = catalog.createDataset("default", "对比评测", "", List.of(
                new RagEvalQuestion("电话是多少", List.of("c1"), List.of("13800000000"), "13800000000", "contact")
        ));
        RagEvalRun left = catalog.createRun(dataset.datasetId(), "default", "baseline", Map.of("finalTopK", 5));
        catalog.completeRun(left.runId(), new RagEvaluationResult(1, 1.0, 1.0, 1.0, List.of(), 0.9, 0.9, 0.9, 0.9, 0.0, 0.0), List.of());
        RagEvalRun right = catalog.createRun(dataset.datasetId(), "default", "candidate", Map.of("finalTopK", 5));
        catalog.completeRun(right.runId(), new RagEvaluationResult(1, 1.0, 0.5, 1.0, List.of(), 0.9, 0.5, 0.9, 0.9, 0.0, 0.0), List.of());

        RagEvalRunComparison comparison = catalog.compareRuns(left.runId(), right.runId());

        assertTrue(comparison.degraded());
        assertEquals(-0.4, comparison.metricDiffs().get("contextRecall"), 0.0001);
        assertTrue(comparison.majorDegradationReasons().stream().anyMatch(reason -> reason.contains("检索召回问题")));
    }

    @Test
    void evalCatalogTrendDerivesPassedForLegacyMetrics() throws Exception {
        EvalCatalog catalog = EvalCatalog.fromEnv(null);
        RagEvalDataset dataset = catalog.createDataset("default", "历史评测", "", List.of(
                new RagEvalQuestion("电话是多少", List.of("c1"), List.of("13800000000"), "13800000000", "contact")
        ));
        RagEvalRun run = catalog.createRun(dataset.datasetId(), "default", "legacy", Map.of("finalTopK", 5));
        RagEvalRun oldShape = new RagEvalRun(run.runId(), run.datasetId(), run.kbId(), run.name(), "COMPLETED", run.createTime(), run.startTime(), run.endTime(), Map.of(
                "contextPrecision", 1.0,
                "contextRecall", 1.0,
                "answerRelevancy", 1.0,
                "faithfulness", 1.0,
                "hallucinationRate", 0.0,
                "refusalRate", 0.0
        ));
        Field runsField = EvalCatalog.class.getDeclaredField("memoryRuns");
        runsField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, RagEvalRun> runs = (Map<String, RagEvalRun>) runsField.get(catalog);
        runs.put(oldShape.runId(), oldShape);

        RagEvalTrend trend = catalog.trends(dataset.datasetId(), 10);

        assertTrue(trend.points().get(0).passed());
        assertTrue(trend.points().get(0).failureReasons().isEmpty());
    }

    @Test
    void evalCatalogTrendsIgnoreIncompleteRuns() {
        EvalCatalog catalog = EvalCatalog.fromEnv(null);
        RagEvalDataset dataset = catalog.createDataset("default", "趋势状态过滤", "", List.of());
        RagEvalRun running = catalog.createRun(dataset.datasetId(), "default", "running", Map.of());
        RagEvalRun failed = catalog.createRun(dataset.datasetId(), "default", "failed", Map.of());
        catalog.failRun(failed.runId(), "boom");
        RagEvalRun completed = catalog.createRun(dataset.datasetId(), "default", "completed", Map.of());
        catalog.completeRun(completed.runId(), new RagEvaluationResult(1, 1.0, 1.0, 1.0, List.of(), 1.0, 1.0, 1.0, 1.0, 0.0, 0.0), List.of());

        RagEvalTrend trend = catalog.trends(dataset.datasetId(), 10);

        assertEquals(1, trend.points().size());
        assertEquals(completed.runId(), trend.points().get(0).runId());
        assertTrue(catalog.run(running.runId()).isPresent());
    }

    @Test
    void evalCatalogCompareRejectsIncompleteRuns() {
        EvalCatalog catalog = EvalCatalog.fromEnv(null);
        RagEvalDataset dataset = catalog.createDataset("default", "状态校验", "", List.of());
        RagEvalRun running = catalog.createRun(dataset.datasetId(), "default", "running", Map.of());
        RagEvalRun completed = catalog.createRun(dataset.datasetId(), "default", "completed", Map.of());
        catalog.completeRun(completed.runId(), new RagEvaluationResult(1, 1.0, 1.0, 1.0, List.of(), 1.0, 1.0, 1.0, 1.0, 0.0, 0.0), List.of());

        assertThrows(IllegalArgumentException.class, () -> catalog.compareRuns(running.runId(), completed.runId()));
    }

    @Test
    void evalCatalogCompareRejectsDifferentDatasets() {
        EvalCatalog catalog = EvalCatalog.fromEnv(null);
        RagEvalDataset leftDataset = catalog.createDataset("default", "left", "", List.of());
        RagEvalDataset rightDataset = catalog.createDataset("default", "right", "", List.of());
        RagEvalRun left = catalog.createRun(leftDataset.datasetId(), "default", "left", Map.of());
        RagEvalRun right = catalog.createRun(rightDataset.datasetId(), "default", "right", Map.of());
        catalog.completeRun(left.runId(), new RagEvaluationResult(1, 1.0, 1.0, 1.0, List.of(), 1.0, 1.0, 1.0, 1.0, 0.0, 0.0), List.of());
        catalog.completeRun(right.runId(), new RagEvaluationResult(1, 1.0, 1.0, 1.0, List.of(), 1.0, 1.0, 1.0, 1.0, 0.0, 0.0), List.of());

        assertThrows(IllegalArgumentException.class, () -> catalog.compareRuns(left.runId(), right.runId()));
    }

    @Test
    void evalCatalogSupportsQuestionCrudWithoutMysql() {
        EvalCatalog catalog = EvalCatalog.fromEnv(null);
        RagEvalDataset dataset = catalog.createDataset("default", "样本管理", "", List.of());

        RagEvalQuestion added = catalog.addQuestion(dataset.datasetId(), new RagEvalQuestion("候选人电话", List.of("c1"), List.of("13800000000"), "13800000000", "contact"));
        RagEvalQuestion updated = catalog.updateQuestion(dataset.datasetId(), added.questionId(), new RagEvalQuestion("候选人手机号", List.of("c2"), List.of("手机号"), "13800000000", "contact"));
        catalog.deleteQuestion(dataset.datasetId(), added.questionId());

        assertFalse(added.questionId().isBlank());
        assertEquals("候选人手机号", updated.question());
        assertEquals(List.of("c2"), updated.expectedChunkIds());
        assertTrue(catalog.questions(dataset.datasetId()).isEmpty());
        assertEquals(0, catalog.datasets().get(0).questionCount());
    }

    @Test
    void evalCatalogIsolatesDatasetsRunsAndTrendsByOwner() {
        EvalCatalog catalog = EvalCatalog.fromEnv(null);
        RagEvalDataset userADataset = catalog.createDataset("user-a", "default", "A 评测", "", List.of(
                new RagEvalQuestion("A 问题", List.of("a1"), List.of("AlphaOnly"))
        ));
        RagEvalDataset userBDataset = catalog.createDataset("user-b", "default", "B 评测", "", List.of(
                new RagEvalQuestion("B 问题", List.of("b1"), List.of("BetaOnly"))
        ));

        assertEquals(List.of(userADataset.datasetId()), catalog.datasets("user-a").stream().map(RagEvalDataset::datasetId).toList());
        assertEquals(List.of(userBDataset.datasetId()), catalog.datasets("user-b").stream().map(RagEvalDataset::datasetId).toList());
        assertThrows(IllegalArgumentException.class, () -> catalog.questions("user-a", userBDataset.datasetId()));

        RagEvalRun userARun = catalog.createRun("user-a", userADataset.datasetId(), "default", "A run", Map.of());
        RagEvalRun userBRun = catalog.createRun("user-b", userBDataset.datasetId(), "default", "B run", Map.of());
        catalog.completeRun(userARun.runId(), new RagEvaluationResult(1, 1.0, 1.0, 1.0, List.of(), 1.0, 1.0, 1.0, 1.0, 0.0, 0.0), List.of());
        catalog.completeRun(userBRun.runId(), new RagEvaluationResult(1, 1.0, 1.0, 1.0, List.of(), 1.0, 1.0, 1.0, 1.0, 0.0, 0.0), List.of());

        assertEquals(List.of(userARun.runId()), catalog.runs("user-a").stream().map(RagEvalRun::runId).toList());
        assertTrue(catalog.run("user-a", userBRun.runId()).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> catalog.compareRuns("user-a", userARun.runId(), userBRun.runId()));
        assertEquals(List.of(userARun.runId()), catalog.trends("user-a", null, 10).points().stream().map(RagEvalTrend.RagEvalTrendPoint::runId).toList());
    }

    @Test
    void evalCatalogQuestionCrudRejectsUnknownDatasetWithoutMysql() {
        EvalCatalog catalog = EvalCatalog.fromEnv(null);

        assertThrows(IllegalArgumentException.class, () -> catalog.addQuestion("missing", new RagEvalQuestion("问题", List.of(), List.of())));
        assertThrows(IllegalArgumentException.class, () -> catalog.updateQuestion("missing", "q1", new RagEvalQuestion("问题", List.of(), List.of())));
        assertThrows(IllegalArgumentException.class, () -> catalog.deleteQuestion("missing", "q1"));
    }

    @Test
    void formalEvaluationRejectsDatasetSmallerThanFifty() {
        EvalCatalog catalog = EvalCatalog.fromEnv(null);
        RagEvalDataset dataset = catalog.createDataset("default", "小样本正式评测", "", List.of(
                new RagEvalQuestion("电话是多少", List.of("c1"), List.of("13800000000"))
        ));
        KnowledgeBase knowledgeBase = knowledgeBase(catalog);

        assertThrows(IllegalArgumentException.class, () -> knowledgeBase.createEvaluationRun(
                new RagEvalRunRequest(dataset.datasetId(), "default", "formal", 5, 5, 5, true)
        ));
    }

    @Test
    void debugEvaluationAllowsSmallDatasetWithSampleSizeWarning() {
        EvalCatalog catalog = EvalCatalog.fromEnv(null);
        RagEvalDataset dataset = catalog.createDataset("default", "小样本调试评测", "", List.of(
                new RagEvalQuestion("电话是多少", List.of("c1"), List.of("13800000000"))
        ));
        KnowledgeBase knowledgeBase = knowledgeBase(catalog);

        RagEvalRun run = knowledgeBase.createEvaluationRun(new RagEvalRunRequest(dataset.datasetId(), "default", "debug", 5, 5, 5, false));

        assertEquals("COMPLETED", run.status());
        assertEquals(Boolean.TRUE, run.metrics().get("sampleSizeWarning"));
    }

    private KnowledgeBase knowledgeBase(EvalCatalog catalog) {
        EmbeddingModel embeddingModel = new EmbeddingModel() {
            @Override
            public Vector embed(String text) {
                return new Vector(new double[]{1.0, 0.0, 0.0});
            }

            @Override
            public int dimensions() {
                return 3;
            }
        };
        return new KnowledgeBase(
                new Chunker(),
                embeddingModel,
                new InMemoryVectorStore(new SimpleReranker()),
                DocumentCatalog.fromEnv(null),
                ChunkCatalog.fromEnv(null),
                catalog,
                500,
                50,
                0.7,
                0.3,
                0.0,
                null
        );
    }
}
