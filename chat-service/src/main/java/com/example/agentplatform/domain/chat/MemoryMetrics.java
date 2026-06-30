package com.example.agentplatform.domain.chat;

import java.util.Map;

public record MemoryMetrics(
        long totalCount,
        Map<String, Long> statusCounts,
        Map<String, Long> actionCounts,
        long recallHitCount,
        double utilizationRate,
        long conflictResolvedCount,
        double conflictRate,
        long expiredCount,
        long deletedCount
) {
}
