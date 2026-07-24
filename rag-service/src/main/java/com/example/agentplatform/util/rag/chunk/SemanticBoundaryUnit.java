package com.example.agentplatform.util.rag.chunk;

import com.example.agentplatform.domain.rag.DocumentBlockType;

public record SemanticBoundaryUnit(
        String id,
        String blockId,
        DocumentBlockType type,
        String content
) {
}
