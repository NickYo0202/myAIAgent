package com.example.agentplatform.service.rag;

import java.time.Duration;

public record DocumentIngestionLimits(
        long maxUploadBytes,
        int maxExtractedCharacters,
        int maxPages,
        int maxChunks,
        Duration maxExecutionTime,
        int embeddingBatchSize,
        int vectorBatchSize
) {
    public static DocumentIngestionLimits defaults() {
        return new DocumentIngestionLimits(
                50L * 1024 * 1024,
                20_000_000,
                2_000,
                20_000,
                Duration.ofMinutes(30),
                32,
                100
        );
    }

    public DocumentIngestionLimits {
        if (maxUploadBytes <= 0 || maxExtractedCharacters <= 0 || maxPages <= 0 || maxChunks <= 0
                || maxExecutionTime == null || maxExecutionTime.isNegative() || maxExecutionTime.isZero()
                || embeddingBatchSize <= 0 || vectorBatchSize <= 0) {
            throw new IllegalArgumentException("导入限制必须为正数。");
        }
        embeddingBatchSize = Math.min(32, embeddingBatchSize);
        vectorBatchSize = Math.min(100, vectorBatchSize);
    }
}
