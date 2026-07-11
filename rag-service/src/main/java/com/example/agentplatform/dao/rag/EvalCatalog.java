package com.example.agentplatform.dao.rag;

import com.example.agentplatform.domain.rag.RagEvalDataset;
import com.example.agentplatform.domain.rag.RagEvalQuestion;
import com.example.agentplatform.domain.rag.RagEvalRun;
import com.example.agentplatform.domain.rag.RagEvalRunComparison;
import com.example.agentplatform.domain.rag.RagEvalRunItem;
import com.example.agentplatform.domain.rag.RagEvalTrend;
import com.example.agentplatform.domain.rag.RagEvaluationResult;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class EvalCatalog {
    private static final String LEGACY_USER = "legacy-user";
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
        return createDataset(LEGACY_USER, kbId, name, description, questions);
    }

    public RagEvalDataset createDataset(String ownerUserId, String kbId, String name, String description, List<RagEvalQuestion> questions) {
        List<RagEvalQuestion> safeQuestions = questions == null ? List.of() : questions.stream().map(this::withQuestionId).toList();
        if (mysql.enabled()) {
            return mysql.createDataset(ownerUserId, kbId, name, description, safeQuestions);
        }
        RagEvalDataset dataset = new RagEvalDataset(UUID.randomUUID().toString(), kbId, name, description, Instant.now(), safeQuestions.size(), ownerUserId);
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

    public List<RagEvalDataset> datasets(String ownerUserId) {
        return datasets().stream()
                .filter(dataset -> owns(ownerUserId, dataset.ownerUserId()))
                .toList();
    }

    public List<RagEvalQuestion> questions(String datasetId) {
        return mysql.enabled() ? mysql.questions(datasetId) : memoryQuestions.getOrDefault(datasetId, List.of());
    }

    public List<RagEvalQuestion> questions(String ownerUserId, String datasetId) {
        ensureDatasetExists(ownerUserId, datasetId);
        return questions(datasetId);
    }

    public RagEvalQuestion addQuestion(String datasetId, RagEvalQuestion question) {
        return addQuestion(LEGACY_USER, datasetId, question);
    }

    public RagEvalQuestion addQuestion(String ownerUserId, String datasetId, RagEvalQuestion question) {
        if (mysql.enabled()) {
            return mysql.addQuestion(ownerUserId, datasetId, question);
        }
        ensureDatasetExists(ownerUserId, datasetId);
        RagEvalQuestion saved = withQuestionId(question);
        List<RagEvalQuestion> existing = new ArrayList<>(memoryQuestions.getOrDefault(datasetId, List.of()));
        existing.add(saved);
        memoryQuestions.put(datasetId, List.copyOf(existing));
        refreshMemoryDatasetQuestionCount(datasetId, existing.size());
        return saved;
    }

    public RagEvalQuestion updateQuestion(String datasetId, String questionId, RagEvalQuestion question) {
        return updateQuestion(LEGACY_USER, datasetId, questionId, question);
    }

    public RagEvalQuestion updateQuestion(String ownerUserId, String datasetId, String questionId, RagEvalQuestion question) {
        if (mysql.enabled()) {
            return mysql.updateQuestion(ownerUserId, datasetId, questionId, question);
        }
        ensureDatasetExists(ownerUserId, datasetId);
        List<RagEvalQuestion> existing = new ArrayList<>(memoryQuestions.getOrDefault(datasetId, List.of()));
        for (int i = 0; i < existing.size(); i++) {
            if (questionId.equals(existing.get(i).questionId())) {
                RagEvalQuestion updated = new RagEvalQuestion(questionId, question.question(), question.expectedChunkIds(), question.answerKeywords(), question.expectedAnswer(), question.category());
                existing.set(i, updated);
                memoryQuestions.put(datasetId, List.copyOf(existing));
                return updated;
            }
        }
        throw new IllegalArgumentException("评测问题不存在。");
    }

    public void deleteQuestion(String datasetId, String questionId) {
        deleteQuestion(LEGACY_USER, datasetId, questionId);
    }

    public void deleteQuestion(String ownerUserId, String datasetId, String questionId) {
        if (mysql.enabled()) {
            mysql.deleteQuestion(ownerUserId, datasetId, questionId);
            return;
        }
        ensureDatasetExists(ownerUserId, datasetId);
        List<RagEvalQuestion> existing = new ArrayList<>(memoryQuestions.getOrDefault(datasetId, List.of()));
        boolean removed = existing.removeIf(question -> questionId.equals(question.questionId()));
        if (!removed) {
            throw new IllegalArgumentException("评测问题不存在。");
        }
        memoryQuestions.put(datasetId, List.copyOf(existing));
        refreshMemoryDatasetQuestionCount(datasetId, existing.size());
    }

    public RagEvalRun createRun(String datasetId, String kbId, String name, Map<String, Object> config) {
        return createRun(LEGACY_USER, datasetId, kbId, name, config);
    }

    public RagEvalRun createRun(String ownerUserId, String datasetId, String kbId, String name, Map<String, Object> config) {
        ensureDatasetExists(ownerUserId, datasetId);
        if (mysql.enabled()) {
            return mysql.createRun(ownerUserId, datasetId, kbId, name, config);
        }
        Instant now = Instant.now();
        RagEvalRun run = new RagEvalRun(UUID.randomUUID().toString(), datasetId, kbId, name, "RUNNING", now, now, now, Map.of(), ownerUserId);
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
                    metrics(result),
                    existing.ownerUserId()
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
                    Map.of("error", errorMessage == null ? "" : errorMessage),
                    existing.ownerUserId()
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

    public List<RagEvalRun> runs(String ownerUserId) {
        return runs().stream()
                .filter(run -> owns(ownerUserId, run.ownerUserId()))
                .toList();
    }

    public Optional<RagEvalRun> run(String runId) {
        return mysql.enabled() ? mysql.run(runId) : Optional.ofNullable(memoryRuns.get(runId));
    }

    public Optional<RagEvalRun> run(String ownerUserId, String runId) {
        return run(runId).filter(run -> owns(ownerUserId, run.ownerUserId()));
    }

    public List<RagEvalRunItem> runItems(String runId) {
        return mysql.enabled() ? mysql.runItems(runId) : memoryRunItems.getOrDefault(runId, List.of());
    }

    public List<RagEvalRunItem> runItems(String ownerUserId, String runId) {
        ensureRunExists(ownerUserId, runId);
        return runItems(runId);
    }

    public RagEvalRunComparison compareRuns(String leftRunId, String rightRunId) {
        return compareRuns(null, leftRunId, rightRunId);
    }

    public RagEvalRunComparison compareRuns(String ownerUserId, String leftRunId, String rightRunId) {
        RagEvalRun left = run(leftRunId).orElseThrow(() -> new IllegalArgumentException("左侧评测运行不存在。"));
        RagEvalRun right = run(rightRunId).orElseThrow(() -> new IllegalArgumentException("右侧评测运行不存在。"));
        if (ownerUserId != null && (!owns(ownerUserId, left.ownerUserId()) || !owns(ownerUserId, right.ownerUserId()))) {
            throw new IllegalArgumentException("评测运行不存在。");
        }
        if (!"COMPLETED".equals(left.status()) || !"COMPLETED".equals(right.status())) {
            throw new IllegalArgumentException("只能对比已完成的评测运行。");
        }
        if (!Objects.equals(left.datasetId(), right.datasetId())) {
            throw new IllegalArgumentException("只能对比同一评测集下的运行。");
        }
        Map<String, Double> diffs = new LinkedHashMap<>();
        List<String> reasons = new ArrayList<>();
        boolean degraded = false;
        for (String metric : comparableMetrics()) {
            double diff = number(right.metrics().get(metric)) - number(left.metrics().get(metric));
            diffs.put(metric, diff);
            if (isMetricDegraded(metric, diff)) {
                degraded = true;
                reasons.add(metric + " 退化 " + diff);
            }
        }
        if (degraded) {
            reasons.addAll(diagnosis(right.metrics()));
        }
        return new RagEvalRunComparison(leftRunId, rightRunId, Map.copyOf(diffs), degraded, List.copyOf(reasons));
    }

    public RagEvalTrend trends(String datasetId, int limit) {
        return trends(null, datasetId, limit);
    }

    public RagEvalTrend trends(String ownerUserId, String datasetId, int limit) {
        int safeLimit = Math.max(1, Math.min(limit > 0 ? limit : 20, 100));
        List<RagEvalTrend.RagEvalTrendPoint> points = runs().stream()
                .filter(run -> "COMPLETED".equals(run.status()))
                .filter(run -> ownerUserId == null || owns(ownerUserId, run.ownerUserId()))
                .filter(run -> datasetId == null || datasetId.isBlank() || datasetId.equals(run.datasetId()))
                .sorted(Comparator.comparing(RagEvalRun::createTime).reversed())
                .limit(safeLimit)
                .map(run -> new RagEvalTrend.RagEvalTrendPoint(
                        run.runId(),
                        run.name(),
                        run.createTime(),
                        run.endTime(),
                        run.metrics(),
                        passedMetric(run.metrics()),
                        failureReasonsMetric(run.metrics())
                ))
                .toList();
        return new RagEvalTrend(datasetId == null ? "" : datasetId, points);
    }

    private Map<String, Object> metrics(RagEvaluationResult result) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("total", result.total());
        values.put("hitRateAtK", result.hitRateAtK());
        values.put("recallAtK", result.recallAtK());
        values.put("mrr", result.mrr());
        values.put("contextPrecision", result.contextPrecision());
        values.put("contextRecall", result.contextRecall());
        values.put("answerRelevancy", result.answerRelevancy());
        values.put("faithfulness", result.faithfulness());
        values.put("hallucinationRate", result.hallucinationRate());
        values.put("refusalRate", result.refusalRate());
        values.put("passed", result.passed());
        values.put("failureReasons", result.failureReasons());
        values.put("thresholds", result.thresholds());
        values.put("diagnosis", result.diagnosis());
        values.put("strategyVersion", result.strategyVersion());
        values.put("sampleSizeWarning", result.sampleSizeWarning());
        return Map.copyOf(values);
    }

    private RagEvalQuestion withQuestionId(RagEvalQuestion question) {
        if (question == null) {
            throw new IllegalArgumentException("评测问题不能为空。");
        }
        String questionId = question.questionId() == null || question.questionId().isBlank()
                ? UUID.randomUUID().toString()
                : question.questionId();
        return new RagEvalQuestion(questionId, question.question(), question.expectedChunkIds(), question.answerKeywords(), question.expectedAnswer(), question.category());
    }

    private void refreshMemoryDatasetQuestionCount(String datasetId, int questionCount) {
        RagEvalDataset dataset = memoryDatasets.get(datasetId);
        if (dataset != null) {
            memoryDatasets.put(datasetId, new RagEvalDataset(dataset.datasetId(), dataset.kbId(), dataset.name(), dataset.description(), dataset.createTime(), questionCount, dataset.ownerUserId()));
        }
    }

    private List<String> comparableMetrics() {
        return List.of("hitRateAtK", "recallAtK", "mrr", "contextPrecision", "contextRecall", "answerRelevancy", "faithfulness", "hallucinationRate", "refusalRate");
    }

    private void ensureMemoryDatasetExists(String datasetId) {
        if (datasetId == null || datasetId.isBlank() || !memoryDatasets.containsKey(datasetId)) {
            throw new IllegalArgumentException("评测集不存在。");
        }
    }

    private void ensureDatasetExists(String ownerUserId, String datasetId) {
        RagEvalDataset dataset = mysql.enabled()
                ? datasets().stream().filter(candidate -> candidate.datasetId().equals(datasetId)).findFirst().orElse(null)
                : memoryDatasets.get(datasetId);
        if (dataset == null || !owns(ownerUserId, dataset.ownerUserId())) {
            throw new IllegalArgumentException("评测集不存在。");
        }
    }

    private void ensureRunExists(String ownerUserId, String runId) {
        if (run(ownerUserId, runId).isEmpty()) {
            throw new IllegalArgumentException("评测运行不存在。");
        }
    }

    private boolean owns(String ownerUserId, String targetOwnerUserId) {
        return ownerUserId != null && !ownerUserId.isBlank() && ownerUserId.equals(targetOwnerUserId);
    }

    private boolean isMetricDegraded(String metric, double diff) {
        if ("hallucinationRate".equals(metric) || "refusalRate".equals(metric)) {
            return diff > 0.0001;
        }
        return diff < -0.0001;
    }

    private List<String> diagnosis(Map<String, Object> metrics) {
        List<String> existing = stringListMetric(metrics, "diagnosis");
        if (!existing.isEmpty()) {
            return existing;
        }
        return RagEvaluationResult.diagnosis(
                number(metrics.get("contextPrecision")),
                number(metrics.get("contextRecall")),
                number(metrics.get("answerRelevancy")),
                number(metrics.get("faithfulness")),
                number(metrics.get("hallucinationRate")),
                number(metrics.get("refusalRate"))
        );
    }

    private double number(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        try {
            return Double.parseDouble(String.valueOf(value));
        } catch (Exception ignored) {
            return 0.0;
        }
    }

    private boolean booleanMetric(Map<String, Object> metrics, String key) {
        Object value = metrics.get(key);
        if (value instanceof Boolean bool) {
            return bool;
        }
        return Boolean.parseBoolean(String.valueOf(value));
    }

    private boolean passedMetric(Map<String, Object> metrics) {
        if (metrics.containsKey("passed")) {
            return booleanMetric(metrics, "passed");
        }
        return RagEvaluationResult.failureReasons(
                number(metrics.get("contextPrecision")),
                number(metrics.get("contextRecall")),
                number(metrics.get("answerRelevancy")),
                number(metrics.get("faithfulness")),
                number(metrics.get("hallucinationRate")),
                number(metrics.get("refusalRate"))
        ).isEmpty();
    }

    private List<String> failureReasonsMetric(Map<String, Object> metrics) {
        List<String> existing = stringListMetric(metrics, "failureReasons");
        if (!existing.isEmpty()) {
            return existing;
        }
        return RagEvaluationResult.failureReasons(
                number(metrics.get("contextPrecision")),
                number(metrics.get("contextRecall")),
                number(metrics.get("answerRelevancy")),
                number(metrics.get("faithfulness")),
                number(metrics.get("hallucinationRate")),
                number(metrics.get("refusalRate"))
        );
    }

    private List<String> stringListMetric(Map<String, Object> metrics, String key) {
        Object value = metrics.get(key);
        if (value instanceof List<?> list) {
            return list.stream().map(String::valueOf).toList();
        }
        return List.of();
    }
}
