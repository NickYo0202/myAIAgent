package com.example.agentplatform.domain.rag;

public record LegacyGenerationCandidate(
        String generationId,
        String documentId,
        String ownerUserId,
        String kbId
) {
}
