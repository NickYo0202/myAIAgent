package com.example.agentplatform.domain.rag;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public record RagEvalTrend(
        String datasetId,
        List<RagEvalTrendPoint> points
) {
    public record RagEvalTrendPoint(
            String runId,
            String name,
            Instant createTime,
            Instant endTime,
            Map<String, Object> metrics,
            boolean passed,
            List<String> failureReasons
    ) {
    }
}
