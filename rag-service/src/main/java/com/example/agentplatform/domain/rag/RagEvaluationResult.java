package com.example.agentplatform.domain.rag;

import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;

public record RagEvaluationResult(
        int total,
        double hitRateAtK,
        double recallAtK,
        double mrr,
        List<RagEvaluationItem> items,
        double contextPrecision,
        double contextRecall,
        double answerRelevancy,
        double faithfulness,
        double hallucinationRate,
        double refusalRate,
        boolean passed,
        List<String> failureReasons,
        Map<String, Double> thresholds,
        List<String> diagnosis,
        String strategyVersion,
        boolean sampleSizeWarning
) {
    public RagEvaluationResult(int total, double hitRateAtK, double recallAtK, double mrr, List<RagEvaluationItem> items) {
        this(total, hitRateAtK, recallAtK, mrr, items, recallAtK, recallAtK, 0.0, 0.0, 0.0, 0.0);
    }

    public RagEvaluationResult(int total, double hitRateAtK, double recallAtK, double mrr, List<RagEvaluationItem> items,
                               double contextPrecision, double contextRecall, double answerRelevancy, double faithfulness,
                               double hallucinationRate, double refusalRate) {
        this(total, hitRateAtK, recallAtK, mrr, items, contextPrecision, contextRecall, answerRelevancy, faithfulness,
                hallucinationRate, refusalRate, passes(contextPrecision, contextRecall, answerRelevancy, faithfulness, hallucinationRate, refusalRate),
                failureReasons(contextPrecision, contextRecall, answerRelevancy, faithfulness, hallucinationRate, refusalRate),
                defaultThresholds(),
                diagnosis(contextPrecision, contextRecall, answerRelevancy, faithfulness, hallucinationRate, refusalRate),
                "rag-eval-v1",
                false);
    }

    public RagEvaluationResult {
        items = items == null ? List.of() : List.copyOf(items);
        failureReasons = failureReasons == null ? failureReasons(contextPrecision, contextRecall, answerRelevancy, faithfulness, hallucinationRate, refusalRate) : List.copyOf(failureReasons);
        thresholds = thresholds == null || thresholds.isEmpty() ? defaultThresholds() : Map.copyOf(thresholds);
        diagnosis = diagnosis == null ? diagnosis(contextPrecision, contextRecall, answerRelevancy, faithfulness, hallucinationRate, refusalRate) : List.copyOf(diagnosis);
        strategyVersion = strategyVersion == null || strategyVersion.isBlank() ? "rag-eval-v1" : strategyVersion;
    }

    public RagEvaluationResult withSampleSizeWarning(boolean warning) {
        return new RagEvaluationResult(total, hitRateAtK, recallAtK, mrr, items, contextPrecision, contextRecall,
                answerRelevancy, faithfulness, hallucinationRate, refusalRate, passed, failureReasons, thresholds,
                diagnosis, strategyVersion, warning);
    }

    public static Map<String, Double> defaultThresholds() {
        Map<String, Double> values = new LinkedHashMap<>();
        values.put("faithfulness", 0.80);
        values.put("answerRelevancy", 0.85);
        values.put("contextPrecision", 0.75);
        values.put("contextRecall", 0.75);
        return Map.copyOf(values);
    }

    public static List<String> failureReasons(double contextPrecision, double contextRecall, double answerRelevancy, double faithfulness,
                                              double hallucinationRate, double refusalRate) {
        Map<String, Double> thresholds = defaultThresholds();
        List<String> reasons = new java.util.ArrayList<>();
        if (faithfulness < thresholds.get("faithfulness")) {
            reasons.add("faithfulness below threshold: " + faithfulness + " < " + thresholds.get("faithfulness"));
        }
        if (answerRelevancy < thresholds.get("answerRelevancy")) {
            reasons.add("answerRelevancy below threshold: " + answerRelevancy + " < " + thresholds.get("answerRelevancy"));
        }
        if (contextPrecision < thresholds.get("contextPrecision")) {
            reasons.add("contextPrecision below threshold: " + contextPrecision + " < " + thresholds.get("contextPrecision"));
        }
        if (contextRecall < thresholds.get("contextRecall")) {
            reasons.add("contextRecall below threshold: " + contextRecall + " < " + thresholds.get("contextRecall"));
        }
        if (hallucinationRate > 0.0) {
            reasons.add("hallucinationRate above threshold: " + hallucinationRate + " > 0.0");
        }
        if (refusalRate > 0.2) {
            reasons.add("refusalRate above threshold: " + refusalRate + " > 0.2");
        }
        return List.copyOf(reasons);
    }

    public static List<String> diagnosis(double contextPrecision, double contextRecall, double answerRelevancy, double faithfulness,
                                         double hallucinationRate, double refusalRate) {
        Map<String, Double> thresholds = defaultThresholds();
        List<String> values = new java.util.ArrayList<>();
        if (contextRecall < thresholds.get("contextRecall")) {
            values.add("检索召回问题");
        }
        if (contextPrecision < thresholds.get("contextPrecision")) {
            values.add("Chunk切分或rerank问题");
        }
        if (answerRelevancy < thresholds.get("answerRelevancy")) {
            values.add("Prompt或答案生成问题");
        }
        if (faithfulness < thresholds.get("faithfulness") || hallucinationRate > 0.0) {
            values.add("幻觉问题");
        }
        if (refusalRate > 0.2) {
            values.add("知识覆盖或检索策略问题");
        }
        return List.copyOf(values);
    }

    private static boolean passes(double contextPrecision, double contextRecall, double answerRelevancy, double faithfulness,
                                  double hallucinationRate, double refusalRate) {
        return failureReasons(contextPrecision, contextRecall, answerRelevancy, faithfulness, hallucinationRate, refusalRate).isEmpty();
    }
}
