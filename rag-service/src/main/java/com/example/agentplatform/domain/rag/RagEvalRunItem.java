package com.example.agentplatform.domain.rag;

import java.util.List;

public record RagEvalRunItem(
        String itemId,
        String runId,
        String question,
        String expectedAnswer,
        String answer,
        List<String> returnedChunkIds,
        boolean hit,
        int firstRank,
        double contextPrecision,
        double contextRecall,
        double answerRelevancy,
        double faithfulness,
        boolean hallucinated,
        boolean refused,
        String errorMessage
) {
}
