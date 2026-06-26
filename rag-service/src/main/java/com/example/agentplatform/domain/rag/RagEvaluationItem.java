package com.example.agentplatform.domain.rag;

import java.util.List;

public record RagEvaluationItem(
        String question,
        boolean hit,
        int firstRank,
        double recall,
        List<String> returnedChunkIds,
        double contextPrecision,
        double contextRecall,
        double answerRelevancy,
        double faithfulness,
        boolean refused,
        boolean hallucinated
) {
    public RagEvaluationItem(String question, boolean hit, int firstRank, double recall, List<String> returnedChunkIds) {
        this(question, hit, firstRank, recall, returnedChunkIds, hit ? 1.0 : 0.0, recall, 0.0, 0.0, false, false);
    }
}
