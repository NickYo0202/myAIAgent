package com.example.agentplatform.domain.rag;

import java.util.List;
import java.util.Map;

public record RagEvalRunComparison(
        String leftRunId,
        String rightRunId,
        Map<String, Double> metricDiffs,
        boolean degraded,
        List<String> majorDegradationReasons
) {
}
