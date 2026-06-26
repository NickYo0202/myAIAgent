package com.example.agentplatform.domain.rag;

import java.util.List;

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
        double refusalRate
) {
    public RagEvaluationResult(int total, double hitRateAtK, double recallAtK, double mrr, List<RagEvaluationItem> items) {
        this(total, hitRateAtK, recallAtK, mrr, items, recallAtK, recallAtK, 0.0, 0.0, 0.0, 0.0);
    }
}
