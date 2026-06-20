package com.example.agentplatform.dao.rag;

import com.example.agentplatform.domain.rag.RagEvalDataset;
import com.example.agentplatform.domain.rag.RagEvalQuestion;
import com.example.agentplatform.domain.rag.RagEvalRun;
import com.example.agentplatform.domain.rag.RagEvalRunItem;
import com.example.agentplatform.domain.rag.RagEvaluationResult;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class EvalCatalog {
    private final RagMysql mysql;
    private final Map<String, RagEvalDataset> memoryDatasets = new ConcurrentHashMap<>();
    private final Map<String, List<RagEvalQuestion>> memoryQuestions = new ConcurrentHashMap<>();
    private final Map<String, RagEvalRun> memoryRuns = new ConcurrentHashMap<>();
    private final Map<String, List<RagEvalRunItem>> memoryRunItems = new ConcurrentHashMap<>();

    private EvalCatalog(RagMysql mysql) {
        this.mysql = mysql;
    }

    public static EvalCatalog fromEnv(RagMapper ragMapper) {
        return new EvalCatalog(RagMysql.fromEnv(ragMapper));
    }

    public RagEvalDataset createDataset(String kbId, String name, String description, List<RagEvalQuestion> questions) {
        List<RagEvalQuestion> safeQuestions = questions == null ? List.of() : questions;
        if (mysql.enabled()) {
            return mysql.createDataset(kbId, name, description, safeQuestions);
        }
        RagEvalDataset dataset = new RagEvalDataset(UUID.randomUUID().toString(), kbId, name, description, Instant.now(), safeQuestions.size());
        memoryDatasets.put(dataset.datasetId(), dataset);
        memoryQuestions.put(dataset.datasetId(), List.copyOf(safeQuestions));
        return dataset;
    }

    public List<RagEvalDataset> datasets() {
        if (mysql.enabled()) {
            return mysql.datasets();
        }
        return memoryDatasets.values().stream()
                .sorted(Comparator.comparing(RagEvalDataset::createTime).reversed())
                .toList();
    }

    public List<RagEvalQuestion> questions(String datasetId) {
        return mysql.enabled() ? mysql.questions(datasetId) : memoryQuestions.getOrDefault(datasetId, List.of());
    }

    public RagEvalRun createRun(String datasetId, String kbId, String name, Map<String, Object> config) {
        if (mysql.enabled()) {
            return mysql.createRun(datasetId, kbId, name, config);
        }
        Instant now = Instant.now();
        RagEvalRun run = new RagEvalRun(UUID.randomUUID().toString(), datasetId, kbId, name, "RUNNING", now, now, now, Map.of());
        memoryRuns.put(run.runId(), run);
        memoryRunItems.put(run.runId(), new ArrayList<>());
        return run;
    }

    public void completeRun(String runId, RagEvaluationResult result, List<RagEvalRunItem> items) {
        if (mysql.enabled()) {
            mysql.completeRun(runId, result, items == null ? List.of() : items);
            return;
        }
        RagEvalRun existing = memoryRuns.get(runId);
        if (existing != null) {
            memoryRuns.put(runId, new RagEvalRun(
                    existing.runId(),
                    existing.datasetId(),
                    existing.kbId(),
                    existing.name(),
                    "COMPLETED",
                    existing.createTime(),
                    existing.startTime(),
                    Instant.now(),
                    metrics(result)
            ));
            memoryRunItems.put(runId, List.copyOf(items == null ? List.of() : items));
        }
    }

    public void failRun(String runId, String errorMessage) {
        if (mysql.enabled()) {
            mysql.failRun(runId, errorMessage);
            return;
        }
        RagEvalRun existing = memoryRuns.get(runId);
        if (existing != null) {
            memoryRuns.put(runId, new RagEvalRun(
                    existing.runId(),
                    existing.datasetId(),
                    existing.kbId(),
                    existing.name(),
                    "FAILED",
                    existing.createTime(),
                    existing.startTime(),
                    Instant.now(),
                    Map.of("error", errorMessage == null ? "" : errorMessage)
            ));
        }
    }

    public List<RagEvalRun> runs() {
        if (mysql.enabled()) {
            return mysql.runs();
        }
        return memoryRuns.values().stream()
                .sorted(Comparator.comparing(RagEvalRun::createTime).reversed())
                .toList();
    }

    public Optional<RagEvalRun> run(String runId) {
        return mysql.enabled() ? mysql.run(runId) : Optional.ofNullable(memoryRuns.get(runId));
    }

    public List<RagEvalRunItem> runItems(String runId) {
        return mysql.enabled() ? mysql.runItems(runId) : memoryRunItems.getOrDefault(runId, List.of());
    }

    private Map<String, Object> metrics(RagEvaluationResult result) {
        return Map.of(
                "total", result.total(),
                "hitRateAtK", result.hitRateAtK(),
                "recallAtK", result.recallAtK(),
                "mrr", result.mrr(),
                "contextPrecision", result.contextPrecision(),
                "contextRecall", result.contextRecall(),
                "answerRelevancy", result.answerRelevancy(),
                "faithfulness", result.faithfulness(),
                "hallucinationRate", result.hallucinationRate(),
                "refusalRate", result.refusalRate()
        );
    }
}
