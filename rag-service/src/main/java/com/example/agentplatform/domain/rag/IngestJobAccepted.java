package com.example.agentplatform.domain.rag;

public record IngestJobAccepted(
        String jobId,
        String documentId,
        String name,
        IngestJobStatus status
) {
}
