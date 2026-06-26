package com.example.agentplatform.domain.rag;

import java.time.Instant;
import java.util.Map;

public record RagEvalRun(
        String runId,
        String datasetId,
        String kbId,
        String name,
        String status,
        Instant createTime,
        Instant startTime,
        Instant endTime,
        Map<String, Object> metrics
) {
}
