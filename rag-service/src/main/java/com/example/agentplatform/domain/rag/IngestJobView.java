package com.example.agentplatform.domain.rag;

import java.time.Instant;

public record IngestJobView(
        String jobId,
        String documentId,
        String generationId,
        String kbId,
        String ownerUserId,
        IngestJobStatus status,
        IngestStage stage,
        int attempt,
        int maxAttempts,
        String workerId,
        String errorMessage,
        Instant retryAt,
        Instant heartbeatAt,
        Instant createdAt,
        Instant updatedAt,
        Instant startedAt,
        Instant completedAt
) {
    public IngestJobView {
        kbId = kbId == null || kbId.isBlank() ? "default" : kbId;
        ownerUserId = ownerUserId == null ? "" : ownerUserId;
        status = status == null ? IngestJobStatus.QUEUED : status;
        workerId = workerId == null ? "" : workerId;
        errorMessage = errorMessage == null ? "" : errorMessage;
        createdAt = createdAt == null ? Instant.now() : createdAt;
        updatedAt = updatedAt == null ? createdAt : updatedAt;
        retryAt = retryAt == null ? createdAt : retryAt;
    }

    public boolean terminal() {
        return status == IngestJobStatus.SUCCEEDED
                || status == IngestJobStatus.FAILED
                || status == IngestJobStatus.CANCELLED;
    }
}
